use std::{
    collections::{HashMap, VecDeque},
    io,
    path::{Path as FilePath, PathBuf},
    sync::Arc,
    time::Duration,
};

use axum::{
    Extension, Json, Router,
    body::Body,
    extract::{DefaultBodyLimit, Path, State},
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
    routing::{get, post, put},
};
use sqlx::{PgPool, types::JsonValue};
use tokio::{
    fs::{self, File},
    io::{AsyncReadExt, AsyncWriteExt},
    sync::{Mutex, OnceCell, Semaphore, mpsc},
    time::timeout,
};
use tokio_util::io::ReaderStream;
use tonic::codegen::tokio_stream::wrappers::ReceiverStream;
use tonic::{Code, Request, Streaming, transport::Channel};

use super::{
    DOWNLOAD_PREFIX, MediaRoots, STAGING_DIR,
    media::{MAX_COVER_BYTES, open},
    scan::{check_cover, check_mp3},
};
use crate::session::authenticated_username;

mod artists;
mod lyrics;
mod online;
mod rotation;

mod proto {
    tonic::include_proto!("slopify.downloader.v4");
}

use proto::{
    DownloadPart, DownloadRequest, SearchRequest, ThumbnailRequest, TrackMetadata,
    download_part::Part, downloader_client::DownloaderClient,
};

const SEARCH_TIMEOUT: Duration = Duration::from_secs(12);
const THUMBNAIL_TIMEOUT: Duration = Duration::from_secs(8);
const DOWNLOAD_TIMEOUT: Duration = Duration::from_secs(150);
const MAX_AUDIO_BYTES: u64 = 52 * 1024 * 1024;
const MAX_THUMBNAIL_BYTES: usize = 96 * 1024;
const PREPARED_TRACK_LIMIT: usize = 8;
const INTERNAL: StatusCode = StatusCode::INTERNAL_SERVER_ERROR;
const BAD_GATEWAY: StatusCode = StatusCode::BAD_GATEWAY;

struct Imports {
    downloader: DownloaderClient<Channel>,
    root: PathBuf,
    artist_updates: mpsc::Sender<i64>,
    searches: Semaphore,
    connections: Semaphore,
    downloads: DownloadSlots,
    previews: Semaphore,
    thumbnails: Semaphore,
    lyrics: Semaphore,
    prepared: Mutex<VecDeque<(String, Arc<PreparedTrack>)>>,
}

struct DownloadSlots {
    youtube_music: Semaphore,
    yandex: Semaphore,
}

impl DownloadSlots {
    fn new() -> Self {
        Self {
            youtube_music: Semaphore::new(2),
            yandex: Semaphore::new(2),
        }
    }

    fn for_track(&self, id: &str) -> &Semaphore {
        if yandex_ids(id).is_some() {
            &self.yandex
        } else {
            &self.youtube_music
        }
    }
}

struct PreparedTrack {
    directory: PathBuf,
    single: OnceCell<Single>,
}

pub(crate) async fn routes(
    pool: PgPool,
    endpoint: Option<String>,
    root: Option<PathBuf>,
) -> Result<Router<PgPool>, Box<dyn std::error::Error>> {
    let (Some(endpoint), Some(root)) = (endpoint, root) else {
        return Ok(Router::new());
    };
    let channel = Channel::from_shared(endpoint)?
        .connect_timeout(Duration::from_secs(3))
        .connect_lazy();
    let stage = root.join(STAGING_DIR);
    reset_staging(&stage).await?;
    fs::create_dir_all(stage.join("prepared")).await?;
    let (artist_updates, updates) = mpsc::channel(64);
    let imports = Arc::new(Imports {
        artist_updates,
        downloader: DownloaderClient::new(channel).max_decoding_message_size(128 * 1024),
        root,
        searches: Semaphore::new(2),
        connections: Semaphore::new(2),
        downloads: DownloadSlots::new(),
        previews: Semaphore::new(1),
        thumbnails: Semaphore::new(1),
        lyrics: Semaphore::new(2),
        prepared: Mutex::new(VecDeque::new()),
    });
    tokio::spawn(artists::run(
        pool.clone(),
        imports.downloader.clone(),
        updates,
    ));
    tokio::spawn(rotation::run(pool, imports.downloader.clone()));
    Ok(Router::new()
        .route(
            "/library/tracks/{id}/lyrics",
            get(lyrics::get).head(|| async { StatusCode::METHOD_NOT_ALLOWED }),
        )
        .route("/search", post(search))
        .route("/search/online", post(online::search))
        .route("/search/yandex", post(search_yandex))
        .route("/me/yandex", post(music_login))
        .route("/me/youtube", post(music_login))
        .route("/oauth/google", get(google_callback))
        .route("/me/playlists", post(provider_playlists))
        .route(
            "/search/{provider}/{id}/audio",
            get(preview).head(|| async { StatusCode::METHOD_NOT_ALLOWED }),
        )
        .route(
            "/search/{provider}/{id}/cover",
            get(thumbnail).head(|| async { StatusCode::METHOD_NOT_ALLOWED }),
        )
        .route("/library/imports/{provider}/{id}", put(add))
        .layer(DefaultBodyLimit::max(2048))
        .layer(Extension(imports)))
}

async fn music_session(pool: &PgPool, headers: &HeaderMap) -> Result<(i64, String), StatusCode> {
    sqlx::query_as(
        "SELECT account_id, encode(sha256(token_hash), 'hex') FROM sessions
         WHERE token_hash = sha256(convert_to($1, 'UTF8')) AND expires_at > now()",
    )
    .bind(crate::session::bearer(headers)?)
    .fetch_optional(pool)
    .await
    .map_err(internal)?
    .ok_or(StatusCode::UNAUTHORIZED)
}

const YOUTUBE: &str = "youtube_music";
const YANDEX: &str = "yandex_music";

async fn google_callback(
    Extension(imports): Extension<Arc<Imports>>,
    axum::extract::RawQuery(query): axum::extract::RawQuery,
) -> Result<impl IntoResponse, StatusCode> {
    let query = query
        .filter(|q| q.len() <= 4096)
        .ok_or(StatusCode::BAD_REQUEST)?;
    let _permit = imports.connections.try_acquire().map_err(busy)?;
    let status = timeout(
        SEARCH_TIMEOUT,
        imports
            .downloader
            .clone()
            .google_callback(proto::CallbackRequest { query }),
    )
    .await
    .map_err(|_| StatusCode::GATEWAY_TIMEOUT)?
    .map_err(upstream)?
    .into_inner();
    if status.state != "pending" {
        return Err(StatusCode::BAD_REQUEST);
    }
    Ok((
        [
            (header::CACHE_CONTROL, "no-store"),
            (header::REFERRER_POLICY, "no-referrer"),
            (
                header::CONTENT_SECURITY_POLICY,
                "default-src 'none'; frame-ancestors 'none'",
            ),
        ],
        format!(
            "Введите код {} в приложении Slopify на устройстве, где начали вход. Никому не передавайте этот код.",
            status.user_code
        ),
    ))
}

fn valid_yandex_playlist(playlist: &str, page: &str) -> bool {
    page.is_empty() && (matches!(playlist, "" | "likes") || catalog_id(playlist))
}

async fn provider_playlists(
    State(pool): State<PgPool>,
    Extension(imports): Extension<Arc<Imports>>,
    headers: HeaderMap,
    Json(fields): Json<HashMap<String, String>>,
) -> Result<impl IntoResponse, StatusCode> {
    let (account_id, _) = music_session(&pool, &headers).await?;
    let provider = match fields.get("provider").map(String::as_str) {
        Some(YOUTUBE) => YOUTUBE,
        Some(YANDEX) => YANDEX,
        _ => return Err(StatusCode::UNPROCESSABLE_ENTITY),
    };
    let playlist = fields.get("playlist").cloned().unwrap_or_default();
    let page = fields.get("page").cloned().unwrap_or_default();
    if provider == YANDEX && !valid_yandex_playlist(&playlist, &page) {
        return Err(StatusCode::UNPROCESSABLE_ENTITY);
    }
    let credential = connection(
        pool,
        imports.clone(),
        account_id,
        "internal".into(),
        "resolve".into(),
        provider,
    )
    .await?
    .credential
    .ok_or(StatusCode::PRECONDITION_REQUIRED)?;
    let _permit = imports.searches.try_acquire().map_err(busy)?;
    let mut request = Request::new(proto::PlaylistRequest {
        account_id,
        credential: Some(credential),
        provider: provider.into(),
        playlist,
        page,
    });
    request.set_timeout(SEARCH_TIMEOUT);
    let result = timeout(
        SEARCH_TIMEOUT,
        imports
            .downloader
            .clone()
            .max_decoding_message_size(1024 * 1024)
            .playlists(request),
    )
    .await
    .map_err(|_| StatusCode::GATEWAY_TIMEOUT)?
    .map_err(upstream)?
    .into_inner();
    let lists = result
        .playlists
        .into_iter()
        .map(|list| {
            JsonValue::Object(
                [
                    ("id".into(), list.id.into()),
                    ("name".into(), list.name.into()),
                    ("count".into(), list.count.into()),
                ]
                .into_iter()
                .collect(),
            )
        })
        .collect();
    Ok((
        [(header::CACHE_CONTROL, "no-store")],
        Json(HashMap::from([
            ("playlists", JsonValue::Array(lists)),
            ("tracks", result.tracks.into()),
            ("unavailable", result.unavailable.into()),
            ("next", result.next.into()),
        ])),
    ))
}

fn google_login_action(action: &str) -> bool {
    if let Some(port) = action.strip_prefix("desktop:") {
        return catalog_id(port) && port.len() <= 5 && port.parse::<u16>().is_ok_and(|n| n >= 1024);
    }
    if let Some((state, code)) = action
        .strip_prefix("complete:")
        .and_then(|s| s.split_once(':'))
    {
        return state.len() == 43
            && youtube_id_chars(state)
            && !code.is_empty()
            && code.len() <= 1024
            && code.bytes().all(|b| b.is_ascii_graphic());
    }
    action
        .strip_prefix("confirm:")
        .is_some_and(|pin| pin.len() == 8 && catalog_id(pin))
}

async fn music_login(
    uri: axum::http::Uri,
    State(pool): State<PgPool>,
    Extension(imports): Extension<Arc<Imports>>,
    headers: HeaderMap,
    Json(fields): Json<HashMap<String, String>>,
) -> Result<impl IntoResponse, StatusCode> {
    let (account_id, session) = music_session(&pool, &headers).await?;
    let provider = if uri.path().ends_with("/youtube") {
        YOUTUBE
    } else {
        YANDEX
    };
    let action = fields
        .get("action")
        .ok_or(StatusCode::UNPROCESSABLE_ENTITY)?;
    if !matches!(
        action.as_str(),
        "status" | "start" | "poll" | "cancel" | "disconnect"
    ) && !(provider == YOUTUBE && google_login_action(action))
    {
        return Err(StatusCode::UNPROCESSABLE_ENTITY);
    }
    let status = connection(pool, imports, account_id, session, action.clone(), provider).await?;
    Ok((
        [(header::CACHE_CONTROL, "no-store")],
        Json(HashMap::from([
            ("state", JsonValue::from(status.state)),
            ("code", status.user_code.into()),
            ("interval", status.interval.into()),
            ("remaining", status.remaining.into()),
        ])),
    ))
}

// A refresh token may be single-use. Serialize changes for this account, even
// across API instances. Finish saving the response if an HTTP client leaves.
async fn connection(
    pool: PgPool,
    imports: Arc<Imports>,
    account_id: i64,
    session: String,
    action: String,
    provider: &'static str,
) -> Result<proto::LoginStatus, StatusCode> {
    tokio::spawn(crate::logging::action(
        format!(
            "update_connection account_id={account_id} provider={provider} operation={}",
            action.split(':').next().unwrap_or_default()
        ),
        update_connection(pool, imports, account_id, session, action, provider),
    ))
    .await
    .map_err(internal)?
}

async fn update_connection(
    pool: PgPool,
    imports: Arc<Imports>,
    account_id: i64,
    session: String,
    action: String,
    provider: &'static str,
) -> Result<proto::LoginStatus, StatusCode> {
    let _permit = imports.connections.try_acquire().map_err(busy)?;
    let mut tx = pool.begin().await.map_err(internal)?;
    sqlx::query("SELECT pg_advisory_xact_lock(-$1::bigint)")
        .bind(account_id)
        .execute(&mut *tx)
        .await
        .map_err(internal)?;
    let credential: Option<proto::Credential> = sqlx::query_as(
        "SELECT encrypted_token, nonce, key_version,
                COALESCE(extract(epoch FROM expires_at)::bigint, 0) AS expires_at
         FROM provider_tokens WHERE account_id = $1 AND provider = $2",
    )
    .bind(account_id)
    .bind(provider)
    .fetch_optional(&mut *tx)
    .await
    .map_err(internal)?;
    // A public catalog request must never retrieve another session's pending code.
    if action == "resolve" && credential.is_none() {
        return Ok(proto::LoginStatus::default());
    }
    let mut request = Request::new(proto::LoginRequest {
        action: if action == "resolve" {
            "status".into()
        } else {
            action.clone()
        },
        account_id,
        session,
        credential: credential.clone(),
    });
    request.set_timeout(SEARCH_TIMEOUT);
    let status = timeout(SEARCH_TIMEOUT, async {
        let mut client = imports.downloader.clone();
        if provider == YOUTUBE {
            client.google_login(request).await
        } else {
            client.yandex_login(request).await
        }
    })
    .await
    .map_err(|_| StatusCode::GATEWAY_TIMEOUT)?
    .map_err(upstream)?
    .into_inner();
    if (action == "disconnect" && matches!(status.state.as_str(), "idle" | "desktop"))
        || status.state == "expired"
    {
        sqlx::query("DELETE FROM provider_tokens WHERE account_id=$1 AND provider=$2")
            .bind(account_id)
            .bind(provider)
            .execute(&mut *tx)
            .await
            .map_err(internal)?;
    } else if status.state == "connected" {
        let saved = status.credential.as_ref().ok_or(BAD_GATEWAY)?;
        if credential.as_ref() != Some(saved) {
            sqlx::query(
                "INSERT INTO provider_tokens
                     (account_id, provider, encrypted_token, nonce, key_version, expires_at)
                 VALUES ($1, $6, $2, $3, $4, to_timestamp(NULLIF($5::bigint, 0)))
                 ON CONFLICT (account_id, provider) DO UPDATE SET
                     encrypted_token = EXCLUDED.encrypted_token, nonce = EXCLUDED.nonce,
                     key_version = EXCLUDED.key_version, expires_at = EXCLUDED.expires_at",
            )
            .bind(account_id)
            .bind(&saved.encrypted_token)
            .bind(&saved.nonce)
            .bind(saved.key_version)
            .bind(saved.expires_at)
            .bind(provider)
            .execute(&mut *tx)
            .await
            .map_err(internal)?;
        }
    } else if action == "resolve" {
        return Err(StatusCode::SERVICE_UNAVAILABLE);
    }
    tx.commit().await.map_err(internal)?;
    Ok(status)
}

async fn credential(
    pool: &PgPool,
    imports: &Arc<Imports>,
    account_id: i64,
) -> Result<Option<proto::Credential>, StatusCode> {
    Ok(connection(
        pool.clone(),
        imports.clone(),
        account_id,
        "internal".into(),
        "resolve".into(),
        YANDEX,
    )
    .await?
    .credential)
}

fn search_request(
    fields: &HashMap<String, String>,
    account_id: i64,
) -> Result<Request<SearchRequest>, StatusCode> {
    let query = super::search_query(fields)?;
    let mut request = Request::new(SearchRequest {
        query: query.to_owned(),
        credential: None,
        kind: String::new(),
        account_id,
    });
    request.set_timeout(SEARCH_TIMEOUT);
    Ok(request)
}

async fn search_yandex(
    State(pool): State<PgPool>,
    Extension(imports): Extension<Arc<Imports>>,
    headers: HeaderMap,
    Json(fields): Json<HashMap<String, String>>,
) -> Result<impl IntoResponse, StatusCode> {
    let (account_id, _) = music_session(&pool, &headers).await?;
    let mut request = search_request(&fields, account_id)?;
    request.get_mut().credential = credential(&pool, &imports, account_id).await?;
    let _permit = imports.searches.try_acquire().map_err(busy)?;
    let tracks = timeout(
        SEARCH_TIMEOUT,
        imports.downloader.clone().search_yandex(request),
    )
    .await
    .map_err(|_| StatusCode::GATEWAY_TIMEOUT)?
    .map_err(upstream)?
    .into_inner()
    .tracks
    .into_iter()
    .take(15)
    .map(|t| {
        JsonValue::Object(
            [
                ("id".into(), t.id.into()),
                ("title".into(), t.title.into()),
                ("artist".into(), t.artist.into()),
                ("album".into(), t.album.into()),
                ("year".into(), t.year.into()),
                ("duration_ms".into(), t.duration_ms.into()),
                ("source".into(), "Яндекс Музыка".into()),
                ("cover_url".into(), t.cover_url.into()),
            ]
            .into_iter()
            .collect(),
        )
    })
    .collect::<Vec<_>>();
    Ok(([(header::CACHE_CONTROL, "no-store")], Json(tracks)))
}

async fn search(
    State(pool): State<PgPool>,
    Extension(imports): Extension<Arc<Imports>>,
    headers: HeaderMap,
    Json(fields): Json<HashMap<String, String>>,
) -> Result<impl IntoResponse, StatusCode> {
    let (account_id, _) = music_session(&pool, &headers).await?;
    let request = search_request(&fields, account_id)?;
    let _permit = imports.searches.try_acquire().map_err(busy)?;
    let response = timeout(SEARCH_TIMEOUT, imports.downloader.clone().search(request))
        .await
        .map_err(|_| StatusCode::GATEWAY_TIMEOUT)?
        .map_err(upstream)?;
    let results: Vec<_> = response
        .into_inner()
        .results
        .into_iter()
        .take(15)
        .filter(|entry| video_id(&entry.video_id))
        .map(|entry| {
            HashMap::from([
                ("id", entry.video_id),
                ("title", entry.title),
                ("artist", entry.artist),
                ("source", "YouTube Music".to_owned()),
            ])
        })
        .collect();
    Ok(([(header::CACHE_CONTROL, "no-store")], Json(results)))
}

async fn preview(
    State(pool): State<PgPool>,
    Extension(imports): Extension<Arc<Imports>>,
    Path((provider, id)): Path<(String, String)>,
    headers: HeaderMap,
) -> Result<Response, StatusCode> {
    let (account_id, _) = music_session(&pool, &headers).await?;
    let id = import_key(&provider, &id)?;
    let _permit = imports.previews.try_acquire().map_err(busy)?;
    let (file, metadata) = match existing_import(&pool, &imports, &id).await? {
        Some(single) => {
            let roots = MediaRoots {
                local: Some(imports.root.clone()),
                archive: None,
            };
            open(&roots, &single.audio_path()).await?
        }
        None => {
            let prepared = prepare_track(&pool, &imports, &id, account_id, None).await?;
            let single = prepared.single.get().ok_or(INTERNAL)?;
            let file = File::open(prepared.directory.join(single.filename()))
                .await
                .map_err(internal)?;
            let metadata = file.metadata().await.map_err(internal)?;
            (file, metadata)
        }
    };
    let size = metadata.len();
    Response::builder()
        .header(header::CONTENT_TYPE, "audio/mpeg")
        .header(header::CONTENT_LENGTH, size)
        .header(header::CACHE_CONTROL, "no-store")
        .header(header::X_CONTENT_TYPE_OPTIONS, "nosniff")
        .body(Body::from_stream(ReaderStream::with_capacity(
            file.take(size),
            64 * 1024,
        )))
        .map_err(internal)
}

async fn thumbnail(
    State(pool): State<PgPool>,
    Extension(imports): Extension<Arc<Imports>>,
    Path((provider, id)): Path<(String, String)>,
    headers: HeaderMap,
) -> Result<Response, StatusCode> {
    authenticated_username(&pool, &headers).await?;
    let mut thumbnail = ThumbnailRequest::default();
    let limit = match provider.as_str() {
        "youtube_music" if video_id(&id) => {
            thumbnail.video_id = id;
            MAX_THUMBNAIL_BYTES
        }
        "album" | "artist" if online::youtube_collection(&provider, &id) => {
            thumbnail.browse_id = id;
            artists::LIMIT
        }
        "artist" if catalog_id(&id) => {
            thumbnail.yandex_artist = id;
            artists::LIMIT
        }
        _ => return Err(StatusCode::UNPROCESSABLE_ENTITY),
    };
    let jpeg = timeout(THUMBNAIL_TIMEOUT, async {
        let _permit = imports.thumbnails.acquire().await.map_err(internal)?;
        let mut request = Request::new(thumbnail);
        request.set_timeout(THUMBNAIL_TIMEOUT);
        imports
            .downloader
            .clone()
            .max_decoding_message_size(limit + 16)
            .thumbnail(request)
            .await
            .map(|response| response.into_inner().jpeg)
            .map_err(upstream)
    })
    .await
    .map_err(|_| StatusCode::GATEWAY_TIMEOUT)??;
    if jpeg.len() > limit || !jpeg.starts_with(&[0xff, 0xd8, 0xff]) {
        return Err(BAD_GATEWAY);
    }
    Response::builder()
        .header(header::CONTENT_TYPE, "image/jpeg")
        .header(header::CONTENT_LENGTH, jpeg.len())
        .header(header::CACHE_CONTROL, "no-store")
        .header(header::X_CONTENT_TYPE_OPTIONS, "nosniff")
        .body(Body::from(jpeg))
        .map_err(internal)
}

type Updates = mpsc::Sender<Result<String, std::convert::Infallible>>;

fn event(fields: impl IntoIterator<Item = (&'static str, JsonValue)>) -> String {
    let object = JsonValue::Object(fields.into_iter().map(|(k, v)| (k.into(), v)).collect());
    format!("{object}\n")
}

async fn add(
    State(pool): State<PgPool>,
    Extension(imports): Extension<Arc<Imports>>,
    Path((provider, id)): Path<(String, String)>,
    headers: HeaderMap,
) -> Result<Response, StatusCode> {
    let (account_id, _) = music_session(&pool, &headers).await?;
    let id = import_key(&provider, &id)?;
    let (tx, rx) = mpsc::channel(8);
    // Finish publishing even if the HTTP client cancels or disconnects.
    tokio::spawn(async move {
        let result = crate::logging::action_with(async {
            match imports.downloads.for_track(&id).try_acquire() {
                Ok(_permit) => import_track(&pool, &imports, &id, account_id, &tx).await,
                Err(error) => Err(busy(error)),
            }
        }, |result| {
            let detail = match result {
                Ok((track, _)) => format!("track_id={track}"),
                Err(status) => format!("code={}", status.as_u16()),
            };
            format!("import_track account_id={account_id} provider={provider} import_key={id} {detail}")
        }).await;
        match result {
            Ok((track, album)) => {
                let line = event([("album", album), ("track_id", track.into())]);
                let _ = tx.send(Ok(line)).await;
                drop(tx);
                let _ = imports.artist_updates.send(track).await;
            }
            Err(status) => {
                let _ = tx
                    .send(Ok(event([("error", status.as_u16().into())])))
                    .await;
            }
        }
    });
    Response::builder()
        .header(header::CONTENT_TYPE, "application/x-ndjson")
        .header(header::CACHE_CONTROL, "no-store")
        .header("x-accel-buffering", "no")
        .body(Body::from_stream(ReceiverStream::new(rx)))
        .map_err(internal)
}

fn catalog_id(id: &str) -> bool {
    (1..=32).contains(&id.len()) && id.bytes().all(|c| c.is_ascii_digit())
}

pub(crate) fn import_key(provider: &str, id: &str) -> Result<String, StatusCode> {
    match provider {
        "youtube_music" if video_id(id) => Ok(id.to_owned()),
        "yandex"
            if id
                .split_once('-')
                .is_some_and(|(t, a)| catalog_id(t) && catalog_id(a)) =>
        {
            Ok(format!("yandex:{id}"))
        }
        _ => Err(StatusCode::UNPROCESSABLE_ENTITY),
    }
}

fn yandex_ids(key: &str) -> Option<(&str, &str)> {
    key.strip_prefix("yandex:")?.split_once('-')
}

fn video_id(id: &str) -> bool {
    id.len() == 11 && youtube_id_chars(id)
}

fn youtube_id_chars(id: &str) -> bool {
    id.bytes()
        .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_'))
}

fn busy(_: tokio::sync::TryAcquireError) -> StatusCode {
    StatusCode::TOO_MANY_REQUESTS
}

fn upstream(error: tonic::Status) -> StatusCode {
    match error.code() {
        Code::InvalidArgument => StatusCode::UNPROCESSABLE_ENTITY,
        Code::NotFound => StatusCode::NOT_FOUND,
        Code::DeadlineExceeded | Code::Cancelled => StatusCode::GATEWAY_TIMEOUT,
        Code::ResourceExhausted | Code::FailedPrecondition => StatusCode::SERVICE_UNAVAILABLE,
        _ => BAD_GATEWAY,
    }
}

fn internal(error: impl std::fmt::Display) -> StatusCode {
    crate::logging::log!("YouTube Music import: {error}");
    INTERNAL
}

#[derive(sqlx::FromRow)]
struct Single {
    track_artists: Vec<String>,
    artists: Vec<String>,
    artist: String,
    title: String,
    release_year: i16,
    album: String,
    track_number: i16,
    yandex_id: Option<String>,
    yandex_audio: bool,
}

impl Single {
    fn from_metadata(meta: TrackMetadata) -> Result<Self, StatusCode> {
        fn safe(name: &str) -> bool {
            !name.is_empty()
                && name.len() <= 120
                && name.trim_matches([' ', '.']) == name
                && !name.contains(['/', '\\'])
                && !name.chars().any(char::is_control)
        }
        if !safe(&meta.artist)
            || !meta
                .artists
                .iter()
                .chain(&meta.track_artists)
                .all(|name| safe(name))
            || !safe(&meta.title)
            || !safe(&meta.album)
            || !(1..=32767).contains(&meta.number)
            || (meta.yandex_audio && meta.yandex_id.is_empty())
            || meta.yandex_id.len() > 32
            || !meta.yandex_id.bytes().all(|c| c.is_ascii_digit())
            || meta.artist == STAGING_DIR
            || !(1..=9999).contains(&meta.year)
        {
            return Err(BAD_GATEWAY);
        }
        Ok(Self {
            track_artists: meta.track_artists,
            artists: meta.artists,
            artist: meta.artist,
            title: meta.title,
            release_year: meta.year as i16,
            album: meta.album,
            track_number: meta.number as i16,
            yandex_audio: meta.yandex_audio,
            yandex_id: (!meta.yandex_id.is_empty()).then_some(meta.yandex_id),
        })
    }

    fn directory(&self) -> String {
        format!("{}/[{:04}] {}", self.artist, self.release_year, self.album)
    }

    fn filename(&self) -> String {
        format!("[{:02}] {}.mp3", self.track_number, self.title)
    }

    fn audio_path(&self) -> String {
        format!("{DOWNLOAD_PREFIX}{}/{}", self.directory(), self.filename())
    }
}

async fn import_track(
    pool: &PgPool,
    imports: &Arc<Imports>,
    id: &str,
    account_id: i64,
    updates: &Updates,
) -> Result<(i64, JsonValue), StatusCode> {
    {
        let _guard = super::PUBLICATION.lock().await;
        if let Some(album) = existing_album(pool, imports, id).await? {
            return Ok(album);
        }
    }
    let prepared = prepare_track(pool, imports, id, account_id, Some(updates)).await?;
    let single = prepared.single.get().ok_or(INTERNAL)?;
    // Another request may have published the same recording while we downloaded.
    let _guard = super::PUBLICATION.lock().await;
    if let Some(album) = existing_album(pool, imports, id).await? {
        return Ok(album);
    }
    if let Some(key) = &single.yandex_id
        && let Some(album) = linked_album(pool, "yandex_music", key)
            .await
            .map_err(internal)?
    {
        return Ok(album);
    }
    if let Some((track, _)) = yandex_ids(id)
        && (!single.yandex_audio || single.yandex_id.as_deref() != Some(track))
    {
        return Err(BAD_GATEWAY);
    }
    let stage = imports.root.join(STAGING_DIR).join(id);
    reset_staging(&stage).await.map_err(internal)?;
    fs::create_dir(&stage).await.map_err(internal)?;
    let result = publish_track(pool, &imports.root, id, &stage, &prepared.directory, single).await;
    if let Err(error) = reset_staging(&stage).await {
        internal(error);
    }
    result
}

async fn existing_album(
    pool: &PgPool,
    imports: &Imports,
    id: &str,
) -> Result<Option<(i64, JsonValue)>, StatusCode> {
    let (provider, external) =
        yandex_ids(id).map_or(("youtube_music", id), |(track, _)| ("yandex_music", track));
    if let Some(album) = linked_album(pool, provider, external)
        .await
        .map_err(internal)?
    {
        return Ok(Some(album));
    }
    if let Some(single) = existing_import(pool, imports, id).await? {
        return index_single(pool, &imports.root, id, &single)
            .await
            .map(Some);
    }

    Ok(None)
}

async fn linked_album(
    pool: &PgPool,
    provider: &str,
    external_id: &str,
) -> Result<Option<(i64, JsonValue)>, sqlx::Error> {
    sqlx::query_as(
        "SELECT s.track_id, song->'album' FROM track_sources s JOIN library_songs l ON l.id = s.track_id
         WHERE s.provider = $1 AND s.external_id = $2",
    )
    .bind(provider)
    .bind(external_id)
    .fetch_optional(pool)
    .await
}

pub(super) async fn download_paths(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
) -> Result<std::collections::HashSet<String>, sqlx::Error> {
    let imports = sqlx::query_as::<_, Single>(
        "SELECT track_artists, artists, artist, title, release_year, album, track_number, yandex_id, yandex_audio FROM media_imports",
    )
    .fetch_all(&mut **tx)
    .await?;
    Ok(imports
        .into_iter()
        .map(|single| single.audio_path())
        .collect())
}

async fn existing_import(
    pool: &PgPool,
    imports: &Imports,
    id: &str,
) -> Result<Option<Single>, StatusCode> {
    let single = sqlx::query_as::<_, Single>(
        "SELECT track_artists, artists, artist, title, release_year, album, track_number, yandex_id, yandex_audio FROM media_imports
         WHERE import_key = $1 OR yandex_id = $2",
    )
    .bind(id)
    .bind(yandex_ids(id).map(|(track, _)| track))
    .fetch_optional(pool)
    .await
    .map_err(internal)?;
    if let Some(single) = single
        && fs::try_exists(
            imports
                .root
                .join(single.directory())
                .join(single.filename()),
        )
        .await
        .map_err(internal)?
    {
        return Ok(Some(single));
    }
    Ok(None)
}

async fn prepare_track(
    pool: &PgPool,
    imports: &Arc<Imports>,
    id: &str,
    account_id: i64,
    updates: Option<&Updates>,
) -> Result<Arc<PreparedTrack>, StatusCode> {
    // Finish eviction and update the map even if the initiating client disconnects.
    let cache = imports.clone();
    let video = format!("{account_id}-{id}");
    let track = tokio::spawn(async move {
        let mut entries = cache.prepared.lock().await;
        let track = if let Some(index) = entries.iter().position(|(key, _)| key == &video) {
            entries.remove(index).ok_or(INTERNAL)?.1
        } else {
            if entries.len() >= PREPARED_TRACK_LIMIT {
                let index = entries
                    .iter()
                    .position(|(_, track)| Arc::strong_count(track) == 1)
                    .ok_or(StatusCode::TOO_MANY_REQUESTS)?;
                reset_staging(&entries[index].1.directory)
                    .await
                    .map_err(internal)?;
                entries.remove(index);
            }
            Arc::new(PreparedTrack {
                directory: cache.root.join(STAGING_DIR).join("prepared").join(&video),
                single: OnceCell::new(),
            })
        };
        entries.push_back((video, track.clone()));
        Ok::<_, StatusCode>(track)
    })
    .await
    .map_err(internal)??;
    timeout(
        DOWNLOAD_TIMEOUT,
        track.single.get_or_try_init(|| async {
            reset_staging(&track.directory).await.map_err(internal)?;
            fs::create_dir(&track.directory).await.map_err(internal)?;
            download_to_stage(
                download(pool, imports, id, account_id).await?,
                &track.directory,
                updates,
            )
            .await
        }),
    )
    .await
    .map_err(|_| StatusCode::GATEWAY_TIMEOUT)??;
    Ok(track)
}

async fn reset_staging(path: &FilePath) -> io::Result<()> {
    match fs::remove_dir_all(path).await {
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
        result => result,
    }
}

async fn publish_track(
    pool: &PgPool,
    root: &FilePath,
    id: &str,
    stage: &FilePath,
    prepared: &FilePath,
    single: &Single,
) -> Result<(i64, JsonValue), StatusCode> {
    let destination = root.join(single.directory());
    let artist = root.join(&single.artist);
    match fs::symlink_metadata(&artist).await {
        Ok(metadata) if metadata.is_dir() => {}
        Err(error) if error.kind() == io::ErrorKind::NotFound => {
            fs::create_dir(&artist).await.map_err(internal)?;
        }
        Ok(_) => return Err(StatusCode::CONFLICT),
        Err(error) => return Err(internal(error)),
    }
    let filename = single.filename();
    fs::hard_link(prepared.join(&filename), stage.join(&filename))
        .await
        .map_err(internal)?;
    let cover = prepared.join("cover.jpg");
    if fs::try_exists(&cover).await.map_err(internal)? {
        fs::hard_link(cover, stage.join("cover.jpg"))
            .await
            .map_err(internal)?;
    }
    let existing = match fs::symlink_metadata(&destination).await {
        Ok(meta) if meta.is_dir() => {
            if fs::try_exists(destination.join(&filename))
                .await
                .map_err(internal)?
            {
                return Err(StatusCode::CONFLICT);
            }
            true
        }
        Ok(_) => return Err(StatusCode::CONFLICT),
        Err(e) if e.kind() == io::ErrorKind::NotFound => false,
        Err(e) => return Err(internal(e)),
    };
    let reserved = sqlx::query(
        "INSERT INTO media_imports (import_key, artist, title, release_year, album, track_number, yandex_id, yandex_audio, artists, track_artists)
         SELECT $1, $2, $3, $4, $5, $6, $7, $8, $9, $10
         WHERE NOT EXISTS (
             SELECT 1 FROM albums
             JOIN tracks ON tracks.album_id = albums.id
             WHERE albums.artist_credit = $2 AND albums.title = $5 AND albums.release_year = $4
               AND tracks.track_number = $6
         ) AND NOT EXISTS (
             SELECT 1 FROM track_sources WHERE provider = 'yandex_music' AND external_id = $7
         )
         ON CONFLICT (import_key) DO UPDATE
         SET artist = EXCLUDED.artist, title = EXCLUDED.title, release_year = EXCLUDED.release_year,
             album = EXCLUDED.album, track_number = EXCLUDED.track_number, yandex_id = EXCLUDED.yandex_id,
             yandex_audio = EXCLUDED.yandex_audio, artists = EXCLUDED.artists, track_artists = EXCLUDED.track_artists",
    )
    .bind(id)
    .bind(&single.artist)
    .bind(&single.title)
    .bind(single.release_year)
    .bind(&single.album)
    .bind(single.track_number)
    .bind(&single.yandex_id)
    .bind(single.yandex_audio)
    .bind(&single.artists)
    .bind(&single.track_artists)
    .execute(pool)
    .await
    .map_err(|error| match error.as_database_error() {
        Some(error) if error.is_unique_violation() => StatusCode::CONFLICT,
        _ => internal(error),
    })?;
    if reserved.rows_affected() == 0 {
        return Err(StatusCode::CONFLICT);
    }

    if existing {
        if fs::try_exists(stage.join("cover.jpg"))
            .await
            .map_err(internal)?
        {
            match fs::hard_link(stage.join("cover.jpg"), destination.join("cover.jpg")).await {
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => (),
                result => result.map_err(internal)?,
            }
        }
        fs::hard_link(stage.join(&filename), destination.join(&filename))
            .await
            .map_err(|e| {
                if e.kind() == io::ErrorKind::AlreadyExists {
                    StatusCode::CONFLICT
                } else {
                    internal(e)
                }
            })?;
    } else {
        fs::rename(stage, &destination).await.map_err(internal)?;
    }
    for directory in [destination.as_path(), artist.as_path(), root] {
        File::open(directory)
            .await
            .map_err(internal)?
            .sync_all()
            .await
            .map_err(internal)?;
    }
    index_single(pool, root, id, single).await
}

async fn download(
    pool: &PgPool,
    imports: &Arc<Imports>,
    id: &str,
    account_id: i64,
) -> Result<Streaming<DownloadPart>, StatusCode> {
    let (track, album) = yandex_ids(id).unwrap_or_default();
    let mut request = Request::new(DownloadRequest {
        video_id: if track.is_empty() {
            id.to_owned()
        } else {
            String::new()
        },
        yandex_id: track.to_owned(),
        album_id: album.to_owned(),
        credential: if track.is_empty() {
            None
        } else {
            credential(pool, imports, account_id).await?
        },
        account_id,
    });
    request.set_timeout(DOWNLOAD_TIMEOUT);
    imports
        .downloader
        .clone()
        .download(request)
        .await
        .map(tonic::Response::into_inner)
        .map_err(upstream)
}

async fn download_to_stage(
    mut stream: Streaming<DownloadPart>,
    stage: &FilePath,
    updates: Option<&Updates>,
) -> Result<Single, StatusCode> {
    let meta = loop {
        match stream
            .message()
            .await
            .map_err(upstream)?
            .and_then(|part| part.part)
        {
            Some(Part::Metadata(meta)) => break meta,
            Some(Part::Progress(progress)) => {
                if let Some(tx) = updates {
                    // A slow client must not delay the download or publication.
                    let _ = tx.try_send(Ok(event([
                        ("received", progress.received.into()),
                        ("total", progress.total.into()),
                        ("processing", progress.processing.into()),
                    ])));
                }
            }
            _ => return Err(BAD_GATEWAY),
        }
    };
    let single = Single::from_metadata(meta)?;
    let cover_path = stage.join("cover.jpg");
    let audio_path = stage.join(single.filename());
    let mut cover = None;
    let mut audio = File::create_new(&audio_path).await.map_err(internal)?;
    let mut cover_bytes = 0;
    let mut audio_bytes = 0;
    while let Some(part) = stream.message().await.map_err(upstream)? {
        let (chunk, file, size, limit) = match part.part {
            Some(Part::Cover(bytes)) if !bytes.is_empty() => {
                if cover.is_none() {
                    cover = Some(File::create_new(&cover_path).await.map_err(internal)?);
                }
                (
                    bytes,
                    cover.as_mut().ok_or(INTERNAL)?,
                    &mut cover_bytes,
                    MAX_COVER_BYTES,
                )
            }
            Some(Part::Audio(bytes)) => (bytes, &mut audio, &mut audio_bytes, MAX_AUDIO_BYTES),
            _ => return Err(BAD_GATEWAY),
        };
        *size += chunk.len() as u64;
        if *size > limit {
            return Err(BAD_GATEWAY);
        }
        file.write_all(&chunk).await.map_err(internal)?;
    }
    if let Some(cover) = cover {
        cover.sync_all().await.map_err(internal)?;
    }
    audio.sync_all().await.map_err(internal)?;
    tokio::task::spawn_blocking(move || {
        check_mp3(&audio_path)?;
        if cover_bytes > 0 {
            check_cover(&cover_path, "image/jpeg")?;
        }
        Ok::<_, io::Error>(())
    })
    .await
    .map_err(internal)?
    .map_err(|error| {
        crate::logging::log!("Invalid media from YouTube Music downloader: {error}");
        BAD_GATEWAY
    })?;
    Ok(single)
}

async fn index_single(
    pool: &PgPool,
    root: &FilePath,
    id: &str,
    single: &Single,
) -> Result<(i64, JsonValue), StatusCode> {
    let directory = single.directory();
    let cover = fs::try_exists(root.join(&directory).join("cover.jpg"))
        .await
        .map_err(internal)?
        .then(|| format!("{DOWNLOAD_PREFIX}{directory}/cover.jpg"));
    let audio = single.audio_path();
    let mut tx = pool.begin().await.map_err(internal)?;
    let album_id: i64 = sqlx::query_scalar(
        "INSERT INTO albums (artist_credit, title, release_year, cover_path) VALUES ($1, $2, $3, $4)
         ON CONFLICT (artist_credit, release_year, title) DO UPDATE SET cover_path = COALESCE(albums.cover_path, EXCLUDED.cover_path)
         RETURNING id",
    )
    .bind(&single.artist)
    .bind(&single.album)
    .bind(single.release_year)
    .bind(cover)
    .fetch_one(&mut *tx)
    .await
    .map_err(internal)?;
    sqlx::query("SELECT index_album_artists(id, names) FROM missing_album_artists WHERE id = $1")
        .bind(album_id)
        .execute(&mut *tx)
        .await
        .map_err(internal)?;
    let album: JsonValue = sqlx::query_scalar("SELECT album FROM library_albums WHERE id = $1")
        .bind(album_id)
        .fetch_one(&mut *tx)
        .await
        .map_err(internal)?;
    let (track_id, stored): (i64, String) = sqlx::query_as(
        "INSERT INTO tracks (album_id, title, track_number, audio_path, track_artists) VALUES ($1, $2, $4, $3, $5)
         ON CONFLICT (album_id, track_number) DO UPDATE SET track_number = EXCLUDED.track_number
         RETURNING id, audio_path",
    )
    .bind(album_id)
    .bind(&single.title)
    .bind(&audio)
    .bind(single.track_number)
    .bind(&single.track_artists)
    .fetch_one(&mut *tx)
    .await
    .map_err(internal)?;
    if stored != audio {
        return Err(StatusCode::CONFLICT);
    }
    if yandex_ids(id).is_none() {
        link_source(
            &mut tx,
            track_id,
            "youtube_music",
            id,
            !single.yandex_audio,
            single.yandex_id.is_none(),
        )
        .await?;
    }
    if let Some(key) = &single.yandex_id {
        link_source(
            &mut tx,
            track_id,
            "yandex_music",
            key,
            single.yandex_audio,
            true,
        )
        .await?;
    }
    tx.commit().await.map_err(internal)?;
    Ok((track_id, album))
}

// Select either source independently, keeping older identifiers searchable.
// The caller updates media paths and catalog fields in the same transaction.
async fn link_source(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    track_id: i64,
    provider: &str,
    external_id: &str,
    audio: bool,
    metadata: bool,
) -> Result<(), StatusCode> {
    sqlx::query("SELECT id FROM tracks WHERE id = $1 FOR UPDATE")
        .bind(track_id)
        .fetch_one(&mut **tx)
        .await
        .map_err(internal)?;
    let linked = sqlx::query(
        "INSERT INTO track_sources (track_id, provider, external_id)
         VALUES ($1, $2, $3)
         ON CONFLICT (provider, external_id) DO UPDATE SET track_id = EXCLUDED.track_id
         WHERE track_sources.track_id = EXCLUDED.track_id",
    )
    .bind(track_id)
    .bind(provider)
    .bind(external_id)
    .execute(&mut **tx)
    .await
    .map_err(internal)?;
    if linked.rows_affected() == 0 {
        return Err(StatusCode::CONFLICT);
    }
    if audio || metadata {
        sqlx::query(
            "UPDATE track_sources SET is_audio = is_audio AND NOT $2,
                 is_metadata = is_metadata AND NOT $3
             WHERE track_id = $1 AND ((is_audio AND $2) OR (is_metadata AND $3))",
        )
        .bind(track_id)
        .bind(audio)
        .bind(metadata)
        .execute(&mut **tx)
        .await
        .map_err(internal)?;
        sqlx::query(
            "UPDATE track_sources SET is_audio = is_audio OR $3, is_metadata = is_metadata OR $4
             WHERE provider = $1 AND external_id = $2",
        )
        .bind(provider)
        .bind(external_id)
        .bind(audio)
        .bind(metadata)
        .execute(&mut **tx)
        .await
        .map_err(internal)?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn desktop_google_actions_accept_only_ports_and_bounded_callbacks() {
        assert!(google_login_action("desktop:43210"));
        assert!(!google_login_action("desktop:80"));
        assert!(!google_login_action("desktop:65536"));
        assert!(!google_login_action("desktop:example.org:9000"));
        let prefix = format!("complete:{}:", "a".repeat(43));
        assert!(google_login_action(&format!("{prefix}4/code")));
        assert!(!google_login_action(&prefix));
        assert!(!google_login_action("complete:bad:code"));
        assert!(!google_login_action(&format!(
            "{prefix}{}",
            "a".repeat(1025)
        )));
    }

    #[test]
    fn yandex_playlist_selection_accepts_likes_and_numeric_ids() {
        for id in ["", "likes", "42"] {
            assert!(valid_yandex_playlist(id, ""));
            assert!(!valid_yandex_playlist(id, "next"));
        }
        assert!(!valid_yandex_playlist("likes/42", ""));
        assert!(!valid_yandex_playlist("other", ""));
    }

    #[test]
    fn download_slots_are_independent_per_service() {
        let slots = DownloadSlots::new();
        let youtube_music = slots.for_track("abcdefghijk");
        let yandex = slots.for_track("yandex:12-34");
        let _first = youtube_music.try_acquire().unwrap();
        let second = youtube_music.try_acquire().unwrap();
        let _third = yandex.try_acquire().unwrap();
        let _fourth = yandex.try_acquire().unwrap();
        assert!(slots.for_track("12345678901").try_acquire().is_err());
        assert!(slots.for_track("yandex:13-34").try_acquire().is_err());
        drop(second);
        assert!(youtube_music.try_acquire().is_ok());
        assert!(yandex.try_acquire().is_err());
    }

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn music_account_from_session(pool: PgPool) {
        sqlx::raw_sql(
            "INSERT INTO accounts(username,password_hash,is_admin) VALUES ('alice','x',true),('bob','x',false);
             INSERT INTO sessions(token_hash,account_id)
             SELECT sha256(convert_to(repeat(id::text,64),'UTF8')),id FROM accounts;",
        ).execute(&pool).await.unwrap();
        let mut headers = HeaderMap::new();
        assert_eq!(
            music_session(&pool, &headers).await,
            Err(StatusCode::UNAUTHORIZED)
        );
        sqlx::query("INSERT INTO sessions(token_hash, account_id) VALUES (sha256(convert_to(repeat('3',64),'UTF8')),2)")
            .execute(&pool).await.unwrap();
        let mut sessions = Vec::new();
        for (id, expected) in [("1", 1), ("2", 2), ("3", 2)] {
            let token = id.repeat(64);
            headers.insert(
                header::AUTHORIZATION,
                format!("Bearer {token}").parse().unwrap(),
            );
            let (account, session) = music_session(&pool, &headers).await.unwrap();
            assert_eq!(account, expected);
            assert_ne!(session, token);
            assert!(!sessions.contains(&session));
            sessions.push(session);
        }
    }

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn publish_album(pool: PgPool) {
        let root = std::env::temp_dir().join(format!("slopify-album-{}", std::process::id()));
        fs::create_dir(&root).await.unwrap();
        for number in [2, 103, 104] {
            let single = Single {
                artist: "A, B, C".into(),
                artists: vec!["A, B".into(), "C".into()],
                track_artists: if number == 103 {
                    vec!["A, B".into(), "C".into(), "Guest".into()]
                } else {
                    vec![]
                },
                title: format!("Track {number}"),
                album: "Release".into(),
                release_year: 2025,
                track_number: number,
                yandex_id: Some(number.to_string()),
                yandex_audio: number != 103,
            };
            let id = if number == 104 {
                "yandex:104-25".to_owned()
            } else {
                format!("{number:011}")
            };
            let stage = root.join(&id);
            fs::create_dir(&stage).await.unwrap();
            fs::write(root.join(single.filename()), id.as_bytes())
                .await
                .unwrap();
            let album = publish_track(&pool, &root, &id, &stage, &root, &single)
                .await
                .unwrap();
            assert_eq!(album.1["title"], "Release");
            assert_eq!(album.1["artists"][0], "A, B");
            assert_eq!(album.1["artists"][1], "C");
            let provider: String = sqlx::query_scalar(
                "SELECT provider FROM track_sources JOIN tracks ON tracks.id = track_id
                 WHERE is_audio AND track_number = $1",
            )
            .bind(number)
            .fetch_one(&pool)
            .await
            .unwrap();
            assert_eq!(
                provider,
                if number != 103 {
                    "yandex_music"
                } else {
                    "youtube_music"
                }
            );
            assert_eq!(
                linked_album(&pool, "yandex_music", &number.to_string())
                    .await
                    .unwrap(),
                Some(album)
            );
        }
        let dir = root.join("A, B, C/[2025] Release");
        assert_eq!(
            fs::read(dir.join("[02] Track 2.mp3")).await.unwrap(),
            b"00000000002"
        );
        assert!(dir.join("[103] Track 103.mp3").exists());
        let before: Vec<(i64, JsonValue)> =
            sqlx::query_as("SELECT id, song FROM library_songs ORDER BY id")
                .fetch_all(&pool)
                .await
                .unwrap();
        assert_eq!(before[1].1["artists"][2], "Guest");
        assert_eq!(before[1].1["album"]["id"], before[0].1["album"]["id"]);
        assert_eq!(before[1].1["album"]["artists"].as_array().unwrap().len(), 2);
        sqlx::query("DELETE FROM album_artists")
            .execute(&pool)
            .await
            .unwrap();
        sqlx::query("DELETE FROM track_sources")
            .execute(&pool)
            .await
            .unwrap();
        let recovered: i64 = sqlx::query_scalar("SELECT count(*) FROM unlinked_media_imports")
            .fetch_one(&pool)
            .await
            .unwrap();
        assert_eq!(recovered, 3);
        crate::library::scan::import_at_startup(
            &pool,
            MediaRoots {
                local: Some(root.clone()),
                archive: None,
            },
        )
        .await
        .unwrap();
        let after: Vec<(i64, JsonValue)> =
            sqlx::query_as("SELECT id, song FROM library_songs ORDER BY id")
                .fetch_all(&pool)
                .await
                .unwrap();
        assert_eq!(before, after);
        let providers: Vec<String> = sqlx::query_scalar(
            "SELECT provider FROM track_sources JOIN tracks ON tracks.id = track_id
             WHERE is_audio ORDER BY track_number",
        )
        .fetch_all(&pool)
        .await
        .unwrap();
        assert_eq!(providers, ["yandex_music", "youtube_music", "yandex_music"]);
        let links: i64 = sqlx::query_scalar("SELECT count(*) FROM track_sources JOIN tracks ON tracks.id=track_id WHERE track_number=104")
            .fetch_one(&pool).await.unwrap();
        assert_eq!(links, 1);
        // The same directory can contain manual files and new downloads.
        // Old downloads may still be available only in the read-only volume.
        let music = root.join("music");
        let release = music.join("A, B, C/[2025] Release");
        fs::create_dir_all(&release).await.unwrap();
        let mp3 = [0xff, 0xfb, 0x90, 0, 0, 0, 0, 0, 0, 0];
        fs::write(release.join("[02] Track 2.mp3"), mp3)
            .await
            .unwrap();
        fs::write(release.join("[03] Manual.mp3"), mp3)
            .await
            .unwrap();
        let roots = MediaRoots {
            local: Some(music),
            archive: Some(root.clone()),
        };
        crate::library::scan::import_at_startup(&pool, roots.clone())
            .await
            .unwrap();
        let paths: Vec<String> =
            sqlx::query_scalar("SELECT audio_path FROM tracks ORDER BY track_number")
                .fetch_all(&pool)
                .await
                .unwrap();
        assert_eq!(paths.len(), 4);
        assert_eq!(
            paths[0],
            "/downloads/A, B, C/[2025] Release/[02] Track 2.mp3"
        );
        assert_eq!(paths[1], "A, B, C/[2025] Release/[03] Manual.mp3");
        assert_eq!(open(&roots, &paths[0]).await.unwrap().1.len(), 10);
        assert_eq!(open(&roots, &paths[2]).await.unwrap().1.len(), 11);
        fs::remove_dir_all(root).await.unwrap();
    }

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn switch_sources(pool: PgPool) {
        let single = Single {
            artist: "Artist".into(),
            artists: vec![],
            track_artists: vec![],
            title: "Single".into(),
            release_year: 2026,
            album: "Album".into(),
            track_number: 1,
            yandex_id: None,
            yandex_audio: false,
        };
        let id = "abcdefghijk";
        let album = index_single(&pool, FilePath::new(""), id, &single)
            .await
            .unwrap();
        let track: i64 = sqlx::query_scalar("SELECT id FROM tracks")
            .fetch_one(&pool)
            .await
            .unwrap();
        sqlx::raw_sql(
            "INSERT INTO accounts(username,password_hash) VALUES ('alice','x');
             INSERT INTO playlists(owner_id,name) VALUES (1,'Mix');
             INSERT INTO playlist_tracks(playlist_id,track_id) SELECT 1,id FROM tracks;",
        )
        .execute(&pool)
        .await
        .unwrap();

        let mut tx = pool.begin().await.unwrap();
        link_source(&mut tx, track, "yandex_music", id, false, true)
            .await
            .unwrap();
        link_source(&mut tx, track, "youtube_music", "other", true, false)
            .await
            .unwrap();
        sqlx::query("UPDATE tracks SET title = 'Updated', audio_path = 'new.mp3' WHERE id = $1")
            .bind(track)
            .execute(&mut *tx)
            .await
            .unwrap();
        tx.commit().await.unwrap();

        for (provider, key) in [
            ("youtube_music", id),
            ("yandex_music", id),
            ("youtube_music", "other"),
        ] {
            assert_eq!(
                linked_album(&pool, provider, key).await.unwrap().as_ref(),
                Some(&album)
            );
        }
        let row: (i64, String, String, String, String) = sqlx::query_as(
            "SELECT p.track_id, t.title, t.audio_path, a.provider, m.provider
             FROM playlist_tracks p JOIN tracks t ON t.id = p.track_id
             JOIN track_sources a ON a.track_id = t.id AND a.is_audio
             JOIN track_sources m ON m.track_id = t.id AND m.is_metadata",
        )
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(
            row,
            (
                track,
                "Updated".into(),
                "new.mp3".into(),
                "youtube_music".into(),
                "yandex_music".into()
            )
        );

        let other = Single {
            title: "Other".into(),
            album: "Other".into(),
            ..single
        };
        assert_eq!(
            index_single(&pool, FilePath::new(""), id, &other).await,
            Err(StatusCode::CONFLICT)
        );
        assert_eq!(
            sqlx::query_scalar::<_, i64>("SELECT count(*) FROM tracks")
                .fetch_one(&pool)
                .await
                .unwrap(),
            1
        );
    }
}

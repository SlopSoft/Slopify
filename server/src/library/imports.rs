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
    external::{Recording, catalog_id, video_id, yandex_ids, youtube_collection, youtube_id_chars},
    media::{MAX_COVER_BYTES, open},
    scan::{check_cover, check_mp3},
};
use crate::session::{SessionUse, authenticated_username, session_identity};

mod accounts;
mod artists;
mod catalog;
mod grpc;
mod lyrics;
mod metadata;
mod online;
mod prepare;
mod provider_playlists;
mod publish;
mod rotation;
mod startup;

pub(super) use catalog::download_paths;
pub(crate) use startup::start;

use accounts::{YANDEX, YOUTUBE, credential, music_session};
use catalog::existing_import;
use grpc::upstream;
use metadata::Single;
use prepare::{DownloadSlots, PreparedTrack, prepare_track};
use publish::import_track;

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
const MAX_THUMBNAIL_BYTES: usize = 96 * 1024;
const INTERNAL: StatusCode = StatusCode::INTERNAL_SERVER_ERROR;
const BAD_GATEWAY: StatusCode = StatusCode::BAD_GATEWAY;

pub(crate) struct Imports {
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

pub(crate) fn routes(imports: Option<Arc<Imports>>) -> Router<PgPool> {
    let Some(imports) = imports else {
        return Router::new();
    };
    Router::new()
        .route(
            "/library/tracks/{id}/lyrics",
            get(lyrics::get).head(|| async { StatusCode::METHOD_NOT_ALLOWED }),
        )
        .route("/search", post(search))
        .route("/search/online", post(online::search))
        .route("/search/yandex", post(search_yandex))
        .route("/me/yandex", post(accounts::music_login))
        .route("/me/youtube", post(accounts::music_login))
        .route("/oauth/google", get(accounts::google_callback))
        .route("/me/playlists", post(provider_playlists::list))
        .route(
            "/search/{provider}/{id}/audio",
            get(prepare::preview).head(|| async { StatusCode::METHOD_NOT_ALLOWED }),
        )
        .route(
            "/search/{provider}/{id}/cover",
            get(thumbnail).head(|| async { StatusCode::METHOD_NOT_ALLOWED }),
        )
        .route("/library/imports/{provider}/{id}", put(add))
        .layer(DefaultBodyLimit::max(2048))
        .layer(Extension(imports))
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
        "album" | "artist" if youtube_collection(&provider, &id) => {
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
    let id = Recording::new(&provider, &id)
        .ok_or(StatusCode::UNPROCESSABLE_ENTITY)?
        .import_key();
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

fn busy(_: tokio::sync::TryAcquireError) -> StatusCode {
    StatusCode::TOO_MANY_REQUESTS
}

fn internal(error: impl std::fmt::Display) -> StatusCode {
    crate::logging::log!("Library import: {error}");
    INTERNAL
}

async fn reset_staging(path: &FilePath) -> io::Result<()> {
    match fs::remove_dir_all(path).await {
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
        result => result,
    }
}

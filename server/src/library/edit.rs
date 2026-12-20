use axum::{
    Extension, Json,
    extract::{Path, Request, State},
    http::StatusCode,
};
use sqlx::{PgPool, types::JsonValue as Value};
use std::{
    collections::{HashMap, HashSet},
    path::PathBuf,
};

use super::{DOWNLOAD_PREFIX, MediaRoots, PUBLICATION, STAGING_DIR};
use crate::session::bearer;

mod files;
pub(crate) use files::recover;

const INVALID: StatusCode = StatusCode::UNPROCESSABLE_ENTITY;
const CONFLICT: StatusCode = StatusCode::CONFLICT;
const INTERNAL: StatusCode = StatusCode::INTERNAL_SERVER_ERROR;

fn db(error: sqlx::Error) -> StatusCode {
    if error
        .as_database_error()
        .is_some_and(|e| e.is_unique_violation())
    {
        return CONFLICT;
    }
    crate::logging::log!("Library edit: {error}");
    INTERNAL
}

pub(super) async fn save(
    State(pool): State<PgPool>,
    Extension(roots): Extension<MediaRoots>,
    Path(id): Path<i64>,
    request: Request,
) -> Result<StatusCode, StatusCode> {
    let admin: bool = sqlx::query_scalar(
        "SELECT a.is_admin FROM sessions s JOIN accounts a ON a.id=s.account_id
        WHERE s.token_hash=sha256(convert_to($1,'UTF8')) AND s.expires_at>now()",
    )
    .bind(bearer(request.headers())?)
    .fetch_optional(&pool)
    .await
    .map_err(db)?
    .ok_or(StatusCode::UNAUTHORIZED)?;
    if !admin {
        return Err(StatusCode::FORBIDDEN);
    }
    let root = roots.local.ok_or(StatusCode::SERVICE_UNAVAILABLE)?;
    let Json(body) = <Json<Value> as axum::extract::FromRequest<()>>::from_request(request, &())
        .await
        .map_err(|e| e.status())?;
    // Complete publication even when the editor closes or its HTTP connection drops.
    tokio::spawn(crate::logging::action(
        format!("edit_album album_id={id}"),
        apply(pool, root, id, body),
    ))
    .await
    .map_err(|_| INTERNAL)??;
    Ok(StatusCode::NO_CONTENT)
}

fn name(field: &Value) -> Result<String, StatusCode> {
    let text = field.as_str().ok_or(INVALID)?;
    if text.is_empty()
        || text.len() > 240
        || text.trim() != text
        || matches!(text, "." | "..")
        || text.contains(['/', '\\'])
        || text.contains(char::is_control)
    {
        return Err(INVALID);
    }
    Ok(text.into())
}

#[derive(sqlx::FromRow)]
struct Stored {
    track_artists: Vec<String>,
    id: i64,
    title: String,
    track_number: i16,
    audio_path: String,
}

struct Track {
    track_artists: Vec<String>,
    id: i64,
    title: String,
    number: i16,
    path: String,
    source: String,
    changed: bool,
}

struct Edit {
    id: i64,
    title: String,
    year: i16,
    artists: Vec<String>,
    credit: String,
    tracks: Vec<Track>,
    removed: Vec<i64>,
    cover: Option<String>,
    old_cover: Option<String>,
    image: Option<Vec<u8>>,
    old_paths: Vec<String>,
    new_paths: Vec<String>,
}

fn relative(path: &str) -> &str {
    path.strip_prefix(DOWNLOAD_PREFIX).unwrap_or(path)
}

async fn plan(pool: &PgPool, id: i64, body: Value) -> Result<Edit, StatusCode> {
    let (album, old_cover): (Value, Option<String>) = sqlx::query_as(
        "SELECT album, cover_path FROM library_albums JOIN albums USING(id) WHERE id=$1",
    )
    .bind(id)
    .fetch_optional(pool)
    .await
    .map_err(db)?
    .ok_or(StatusCode::NOT_FOUND)?;
    if body["revision"] != album["revision"] {
        return Err(CONFLICT);
    }
    let title = name(&body["title"])?;
    let year = body["year"]
        .as_i64()
        .filter(|n| (1..=9999).contains(n))
        .ok_or(INVALID)? as i16;
    let artists = body["artists"]
        .as_array()
        .ok_or(INVALID)?
        .iter()
        .map(name)
        .collect::<Result<Vec<_>, _>>()?;
    let credit = artists.join(", ");
    if artists.is_empty()
        || artists.iter().collect::<HashSet<_>>().len() != artists.len()
        || credit.len() > 255
        || credit == STAGING_DIR
    {
        return Err(INVALID);
    }
    let dir = format!("{credit}/[{year:04}] {title}");
    let mut stored: HashMap<_, _> = sqlx::query_as::<_, Stored>(
        "SELECT id,title,track_number,audio_path,track_artists FROM tracks WHERE album_id=$1",
    )
    .bind(id)
    .fetch_all(pool)
    .await
    .map_err(db)?
    .into_iter()
    .map(|t| (t.id, t))
    .collect();
    let mut old_paths = Vec::new();
    let mut new_paths = Vec::new();
    let mut removed = Vec::new();
    for entry in body["removed"].as_array().ok_or(INVALID)? {
        let id = entry.as_i64().ok_or(INVALID)?;
        let old = stored.remove(&id).ok_or(CONFLICT)?;
        old_paths.push(relative(&old.audio_path).to_owned());
        removed.push(id);
    }
    let image = match &body["cover"] {
        Value::Null => None,
        Value::String(data) => {
            let bytes: Vec<u8> = sqlx::query_scalar("SELECT decode($1,'base64')")
                .bind(data)
                .fetch_one(pool)
                .await
                .map_err(|_| INVALID)?;
            if bytes.len() as u64 > super::media::MAX_COVER_BYTES {
                return Err(StatusCode::PAYLOAD_TOO_LARGE);
            }
            Some(bytes)
        }
        _ => return Err(INVALID),
    };
    let mut tracks = Vec::new();
    let mut numbers = HashSet::new();
    let all = image.is_some()
        || album["artist"] != credit
        || album["title"] != title
        || album["release_year"] != year;
    for entry in body["tracks"].as_array().ok_or(INVALID)? {
        let id = entry["id"].as_i64().ok_or(INVALID)?;
        let old = stored.remove(&id).ok_or(CONFLICT)?;
        let title = name(&entry["title"])?;
        let number = entry["number"]
            .as_i64()
            .filter(|n| (1..=32767).contains(n))
            .ok_or(INVALID)? as i16;
        if !numbers.insert(number) {
            return Err(INVALID);
        }
        let source = relative(&old.audio_path).to_owned();
        let changed = all
            || title != old.title
            || number != old.track_number
            || std::path::Path::new(&source).parent() != Some(std::path::Path::new(&dir));
        let mut path = old.audio_path;
        if changed {
            let prefix = if path.starts_with(DOWNLOAD_PREFIX) {
                DOWNLOAD_PREFIX
            } else {
                ""
            };
            path = format!("{prefix}{dir}/[{number:02}] {title}.mp3");
            old_paths.push(source.clone());
            new_paths.push(relative(&path).to_owned());
        }
        tracks.push(Track {
            track_artists: old.track_artists,
            id,
            title,
            number,
            path,
            source,
            changed,
        });
    }
    if !stored.is_empty() {
        return Err(CONFLICT);
    }
    let mut cover = old_cover.clone();
    if tracks.is_empty()
        || image.is_some()
        || old_cover.as_ref().is_some_and(|p| {
            std::path::Path::new(relative(p)).parent() != Some(std::path::Path::new(&dir))
        })
    {
        if let Some(old) = &old_cover {
            old_paths.push(relative(old).to_owned());
        }
        cover = None;
        if !tracks.is_empty() {
            let ext = match image.as_deref() {
                Some(data) if data.starts_with(b"\xff\xd8\xff") => "jpg",
                Some(data) if data.starts_with(b"\x89PNG\r\n\x1a\n") => "png",
                Some(data) if data.starts_with(b"RIFF") => "webp",
                Some(_) => return Err(INVALID),
                None => {
                    old_cover
                        .as_ref()
                        .and_then(|p| p.rsplit_once('.'))
                        .ok_or(INVALID)?
                        .1
                }
            };
            let path = format!("{dir}/cover.{ext}");
            new_paths.push(path.clone());
            cover = Some(path);
        }
    }
    Ok(Edit {
        id,
        title,
        year,
        artists,
        credit,
        tracks,
        removed,
        cover,
        old_cover,
        image,
        old_paths,
        new_paths,
    })
}

async fn apply(pool: PgPool, root: PathBuf, id: i64, body: Value) -> Result<(), StatusCode> {
    let _guard = PUBLICATION
        .try_lock()
        .map_err(|_| StatusCode::TOO_MANY_REQUESTS)?;
    recover(&pool, &root).await?;
    let edit = plan(&pool, id, body).await?;
    let stage: String = sqlx::query_scalar(
        "INSERT INTO pending_library_edit(stage,originals,replacements)
        VALUES ('edit-'||gen_random_uuid()::text,$1,$2) RETURNING stage",
    )
    .bind(&edit.old_paths)
    .bind(&edit.new_paths)
    .fetch_one(&pool)
    .await
    .map_err(db)?;
    let result = publish(&pool, root.clone(), stage.clone(), edit).await;
    if result.is_err() {
        recover(&pool, &root).await?;
    } else {
        files::cleanup(&root, &stage).await;
    }
    result
}

async fn publish(
    pool: &PgPool,
    root: PathBuf,
    stage: String,
    edit: Edit,
) -> Result<(), StatusCode> {
    let staging = root.join(STAGING_DIR).join(&stage);
    let work = staging.clone();
    let (edit, root) = tokio::task::spawn_blocking(move || {
        files::prepare(&root, &work, &edit)?;
        Ok::<_, StatusCode>((edit, root))
    })
    .await
    .map_err(|_| INTERNAL)??;
    let mut tx = pool.begin().await.map_err(db)?;
    let conn = &mut *tx;
    // Keep source links and playlist membership. Move rows aside inside this
    // transaction so swaps cannot collide with immediate unique constraints.
    sqlx::query(
        "DELETE FROM media_imports m USING track_sources s WHERE s.track_id=ANY($1)
        AND ((s.provider='youtube_music' AND s.external_id=m.import_key)
          OR (s.provider='yandex_music' AND s.external_id=m.yandex_id))",
    )
    .bind(&edit.removed)
    .execute(&mut *conn)
    .await
    .map_err(db)?;
    sqlx::query("DELETE FROM tracks WHERE album_id=$1 AND id=ANY($2)")
        .bind(edit.id)
        .bind(&edit.removed)
        .execute(&mut *conn)
        .await
        .map_err(db)?;
    if edit.tracks.is_empty() {
        sqlx::query("DELETE FROM albums WHERE id=$1")
            .bind(edit.id)
            .execute(&mut *conn)
            .await
            .map_err(db)?;
    } else {
        sqlx::query("UPDATE albums SET artist_credit=$2,title=$3,release_year=$4,cover_path=$5,revision=revision+1 WHERE id=$1")
            .bind(edit.id).bind(&edit.credit).bind(&edit.title).bind(edit.year).bind(&edit.cover)
            .execute(&mut *conn).await.map_err(db)?;
        sqlx::query("DELETE FROM album_artists WHERE album_id=$1")
            .bind(edit.id)
            .execute(&mut *conn)
            .await
            .map_err(db)?;
        sqlx::query("SELECT index_album_artists($1,$2)")
            .bind(edit.id)
            .bind(&edit.artists)
            .execute(&mut *conn)
            .await
            .map_err(db)?;
        let temp: i64 = sqlx::query_scalar(
            "INSERT INTO albums(artist_credit,title,release_year) VALUES ($1,$1,1) RETURNING id",
        )
        .bind(&stage)
        .fetch_one(&mut *conn)
        .await
        .map_err(db)?;
        sqlx::query("UPDATE tracks SET album_id=$2,audio_path=$3||'/'||id WHERE album_id=$1")
            .bind(edit.id)
            .bind(temp)
            .bind(&stage)
            .execute(&mut *conn)
            .await
            .map_err(db)?;
        sqlx::query("UPDATE media_imports m SET artist=$2||m.import_key FROM track_sources s JOIN tracks t ON t.id=s.track_id
            WHERE t.album_id=$1 AND ((s.provider='youtube_music' AND s.external_id=m.import_key)
                OR (s.provider='yandex_music' AND s.external_id=m.yandex_id))")
            .bind(temp).bind(&stage).execute(&mut *conn).await.map_err(db)?;
        let ids: Vec<_> = edit.tracks.iter().map(|t| t.id).collect();
        let titles: Vec<_> = edit.tracks.iter().map(|t| &t.title).collect();
        let numbers: Vec<_> = edit.tracks.iter().map(|t| t.number).collect();
        let paths: Vec<_> = edit.tracks.iter().map(|t| &t.path).collect();
        sqlx::query("UPDATE tracks t SET album_id=$1,title=u.title,track_number=u.number,audio_path=u.path
            FROM unnest($2::bigint[], $3::text[], $4::smallint[], $5::text[]) AS u(id,title,number,path)
            WHERE t.id=u.id AND t.album_id=$6")
            .bind(edit.id).bind(ids).bind(titles).bind(numbers).bind(paths).bind(temp)
            .execute(&mut *conn).await.map_err(db)?;
        sqlx::query("UPDATE media_imports m SET artist=$2,album=$3,release_year=$4,title=t.title,track_number=t.track_number,artists=$5,track_artists=t.track_artists
            FROM track_sources s JOIN tracks t ON t.id=s.track_id WHERE t.album_id=$1
            AND ((s.provider='youtube_music' AND s.external_id=m.import_key)
                OR (s.provider='yandex_music' AND s.external_id=m.yandex_id))")
            .bind(edit.id).bind(&edit.credit).bind(&edit.title).bind(edit.year).bind(&edit.artists)
            .execute(&mut *conn).await.map_err(db)?;
        sqlx::query("DELETE FROM albums WHERE id=$1")
            .bind(temp)
            .execute(&mut *conn)
            .await
            .map_err(db)?;
    }
    sqlx::query("DELETE FROM artists WHERE NOT EXISTS (SELECT FROM album_artists WHERE artist_id=artists.id)
             AND NOT EXISTS (SELECT FROM track_credits WHERE artist_id=artists.id)")
        .execute(&mut *conn).await.map_err(db)?;
    sqlx::query("DELETE FROM pending_library_edit WHERE stage=$1")
        .bind(&stage)
        .execute(&mut *conn)
        .await
        .map_err(db)?;
    let (root, old) = tokio::task::spawn_blocking(move || {
        files::install(&root, &staging, &edit)?;
        Ok::<_, StatusCode>((root, edit.old_paths))
    })
    .await
    .map_err(|_| INTERNAL)??;
    tx.commit().await.map_err(db)?;
    let _ = tokio::task::spawn_blocking(move || files::remove_empty_dirs(&root, &old)).await;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{body::Body, http::header};
    use id3::{Tag, TagLike, Version};
    use std::fs;

    #[test]
    fn rejects_path_components() {
        for value in ["", "..", ".", "../secret", "A/B", "C\\D", "\0", " end "] {
            assert_eq!(name(&value.into()), Err(INVALID));
        }
    }

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn edit_and_recover(pool: PgPool) {
        let key: String = sqlx::query_scalar("SELECT gen_random_uuid()::text")
            .fetch_one(&pool)
            .await
            .unwrap();
        let root = std::env::temp_dir().join(key);
        let original = root.join("A/[2024] Old");
        fs::create_dir_all(&original).unwrap();
        let audio = [0xff, 0xfb, 0x90, 0x64, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0];
        for name in ["[01] First.mp3", "[02] Second.mp3"] {
            fs::write(original.join(name), audio).unwrap();
        }
        let roots = MediaRoots {
            local: Some(root.clone()),
            archive: None,
        };
        super::super::import_at_startup(&pool, roots.clone())
            .await
            .unwrap();
        sqlx::raw_sql("INSERT INTO accounts(username,password_hash,is_admin) VALUES ('alice','x',true),('bob','x',false);
            UPDATE tracks SET track_artists=ARRAY['A','Guest'] WHERE id=2;
            INSERT INTO sessions(token_hash,account_id) SELECT sha256(convert_to(repeat(id::text,64),'UTF8')),id FROM accounts;
            INSERT INTO playlists(owner_id,name) VALUES (1,'List');
            INSERT INTO playlist_tracks(playlist_id,track_id) VALUES (1,1);
            INSERT INTO media_imports(import_key,artist,title,release_year,album,track_number) VALUES ('abcdefghijk','A','First',2024,'Old',1);
            INSERT INTO track_sources(provider,external_id,track_id,is_audio) VALUES ('youtube_music','abcdefghijk',1,true);")
            .execute(&pool).await.unwrap();
        let body:Value=r#"{"revision":0,"title":"New","year":2025,"artists":["B","C"],
            "tracks":[{"id":2,"title":"Second","number":1},{"id":1,"title":"Edited","number":2}],
            "removed":[],"cover":"iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="}"#.parse().unwrap();
        let call = |user: &str, data: &Value| {
            let req = Request::builder()
                .header(header::AUTHORIZATION, format!("Bearer {}", user.repeat(64)))
                .header(header::CONTENT_TYPE, "application/json")
                .body(Body::from(data.to_string()))
                .unwrap();
            save(State(pool.clone()), Extension(roots.clone()), Path(1), req)
        };
        assert_eq!(call("2", &body).await, Err(StatusCode::FORBIDDEN));
        let mut partial = body.clone();
        partial["tracks"].as_array_mut().unwrap().pop();
        assert_eq!(call("1", &partial).await, Err(CONFLICT));
        let dest = root.join("B, C/[2025] New");
        fs::create_dir_all(&dest).unwrap();
        let file = dest.join("[02] Edited.mp3");
        fs::write(&file, b"unrelated").unwrap();
        assert_eq!(call("1", &body).await, Err(CONFLICT));
        assert_eq!(fs::read(&file).unwrap(), b"unrelated");
        fs::remove_file(&file).unwrap();
        // Simulate process termination after replacing files but before committing SQL.
        let edit = plan(&pool, 1, body.clone()).await.unwrap();
        let stage = root.join(STAGING_DIR).join("edit-interrupted");
        sqlx::query("INSERT INTO pending_library_edit(stage,originals,replacements) VALUES ('edit-interrupted',$1,$2)")
            .bind(&edit.old_paths).bind(&edit.new_paths).execute(&pool).await.unwrap();
        files::prepare(&root, &stage, &edit).unwrap();
        files::install(&root, &stage, &edit).unwrap();
        recover(&pool, &root).await.unwrap();
        assert_eq!(fs::read(original.join("[01] First.mp3")).unwrap(), audio);
        assert!(!file.exists());
        assert_eq!(call("1", &body).await, Ok(StatusCode::NO_CONTENT));
        assert_eq!(call("1", &body).await, Err(CONFLICT));
        for (path, number) in [(&file, 2), (&dest.join("[01] Second.mp3"), 1)] {
            let tag = Tag::read_from_path(path).unwrap();
            assert_eq!(tag.version(), Version::Id3v23);
            assert_eq!(tag.album_artist(), Some("B, C"));
            assert_eq!(
                tag.artist(),
                Some(if number == 1 { "A, Guest" } else { "B, C" })
            );
            assert_eq!(tag.year(), Some(2025));
            assert_eq!(tag.track(), Some(number));
            assert_eq!(
                tag.pictures().next().unwrap().data,
                fs::read(dest.join("cover.png")).unwrap()
            );
            assert!(fs::read(path).unwrap().ends_with(&audio));
        }
        super::super::import_at_startup(&pool, roots.clone())
            .await
            .unwrap();
        let track: (i64, String, i16) = sqlx::query_as(
            "SELECT t.id,t.title,m.track_number FROM tracks t
            JOIN playlist_tracks p ON p.track_id=t.id JOIN track_sources s ON s.track_id=t.id
            JOIN media_imports m ON m.import_key=s.external_id",
        )
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(track, (1, "Edited".into(), 2));
        let mut deletion = body.clone();
        deletion["revision"] = 1.into();
        deletion["tracks"] = Value::Array(vec![]);
        deletion["removed"] = vec![1, 2].into();
        deletion["cover"] = Value::Null;
        assert_eq!(call("1", &deletion).await, Ok(StatusCode::NO_CONTENT));
        assert!(!file.exists() && !dest.join("cover.png").exists());
        let count:i64=sqlx::query_scalar("SELECT (SELECT count(*) FROM albums)+(SELECT count(*) FROM playlist_tracks)+(SELECT count(*) FROM media_imports)").fetch_one(&pool).await.unwrap();
        assert_eq!(count, 0);
        fs::remove_dir_all(root).unwrap();
    }
}

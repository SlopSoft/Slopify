use std::{
    io::ErrorKind,
    ops::Range,
    path::{Component, Path as FilePath},
    time::UNIX_EPOCH,
};

use axum::{
    Extension,
    body::Body,
    extract::{Path, State},
    http::{HeaderMap, Method, StatusCode, header},
    response::Response,
};
use sqlx::PgPool;
use tokio::{
    fs::{self, File},
    io::{AsyncReadExt, AsyncSeekExt},
};
use tokio_util::io::ReaderStream;

use super::MediaRoots;
use crate::session::authenticated_username;

pub(super) const MAX_COVER_BYTES: u64 = 5 * 1024 * 1024;

pub(super) fn cover_mime(path: &FilePath) -> Option<&'static str> {
    match path
        .extension()
        .and_then(|extension| extension.to_str())?
        .to_ascii_lowercase()
        .as_str()
    {
        "jpg" | "jpeg" => Some("image/jpeg"),
        "png" => Some("image/png"),
        "webp" => Some("image/webp"),
        _ => None,
    }
}

pub(super) async fn audio(
    State(pool): State<PgPool>,
    Extension(roots): Extension<MediaRoots>,
    Path(track_id): Path<i64>,
    method: Method,
    headers: HeaderMap,
) -> Result<Response, StatusCode> {
    authenticated_username(&pool, &headers).await?;
    let path: String = sqlx::query_scalar("SELECT audio_path FROM tracks WHERE id = $1")
        .bind(track_id)
        .fetch_optional(&pool)
        .await
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
        .ok_or(StatusCode::NOT_FOUND)?;
    let (mut file, metadata) = open(&roots, &path).await?;
    let size = metadata.len();
    let mut response = Response::builder()
        .header(header::CONTENT_TYPE, "audio/mpeg")
        .header(header::CACHE_CONTROL, "no-store")
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::X_CONTENT_TYPE_OPTIONS, "nosniff");
    if let Ok(modified) = metadata.modified()
        && let Ok(stamp) = modified.duration_since(UNIX_EPOCH)
    {
        response = response.header(
            header::ETAG,
            format!(
                "W/\"{size:x}-{:x}-{:x}\"",
                stamp.as_secs(),
                stamp.subsec_nanos()
            ),
        );
    }

    let range = if method == Method::GET && !headers.contains_key(header::IF_RANGE) {
        headers
            .get(header::RANGE)
            .and_then(|value| value.to_str().ok())
            .and_then(|value| parse_range(value, size))
    } else {
        None
    };
    let bytes = match range {
        Some(Ok(bytes)) => {
            response = response.status(StatusCode::PARTIAL_CONTENT).header(
                header::CONTENT_RANGE,
                format!("bytes {}-{}/{size}", bytes.start, bytes.end - 1),
            );
            file.seek(std::io::SeekFrom::Start(bytes.start))
                .await
                .map_err(file_error)?;
            bytes
        }
        Some(Err(())) => {
            return response
                .status(StatusCode::RANGE_NOT_SATISFIABLE)
                .header(header::CONTENT_RANGE, format!("bytes */{size}"))
                .body(Body::empty())
                .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR);
        }
        None => 0..size,
    };
    let length = bytes.end - bytes.start;
    let body = if method == Method::HEAD {
        Body::empty()
    } else {
        Body::from_stream(ReaderStream::with_capacity(file.take(length), 64 * 1024))
    };
    response
        .header(header::CONTENT_LENGTH, length)
        .body(body)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)
}

pub(super) async fn artist_photo(
    State(pool): State<PgPool>,
    Path(id): Path<i64>,
    headers: HeaderMap,
) -> Result<Response, StatusCode> {
    authenticated_username(&pool, &headers).await?;
    let jpeg: Vec<u8> = sqlx::query_scalar(
        "SELECT jpeg FROM artist_photos WHERE artist_id=$1 AND jpeg IS NOT NULL",
    )
    .bind(id)
    .fetch_optional(&pool)
    .await
    .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
    .ok_or(StatusCode::NOT_FOUND)?;
    Response::builder()
        .header(header::CONTENT_TYPE, "image/jpeg")
        .header(header::CONTENT_LENGTH, jpeg.len())
        .header(header::CACHE_CONTROL, "private, max-age=86400")
        .header(header::X_CONTENT_TYPE_OPTIONS, "nosniff")
        .body(Body::from(jpeg))
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)
}

pub(super) async fn cover(
    State(pool): State<PgPool>,
    Extension(roots): Extension<MediaRoots>,
    Path(album_id): Path<i64>,
    method: Method,
    headers: HeaderMap,
) -> Result<Response, StatusCode> {
    authenticated_username(&pool, &headers).await?;
    let path: String = sqlx::query_scalar(
        "SELECT cover_path FROM albums WHERE id = $1 AND cover_path IS NOT NULL",
    )
    .bind(album_id)
    .fetch_optional(&pool)
    .await
    .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
    .ok_or(StatusCode::NOT_FOUND)?;
    let mime = cover_mime(FilePath::new(&path)).ok_or(StatusCode::NOT_FOUND)?;
    let (file, metadata) = open(&roots, &path).await?;
    let size = metadata.len();
    if size > MAX_COVER_BYTES {
        return Err(StatusCode::NOT_FOUND);
    }
    let body = if method == Method::HEAD {
        Body::empty()
    } else {
        Body::from_stream(ReaderStream::new(file.take(size)))
    };
    Response::builder()
        .header(header::CONTENT_TYPE, mime)
        .header(header::CONTENT_LENGTH, size)
        .header(header::CACHE_CONTROL, "no-store")
        .header(header::X_CONTENT_TYPE_OPTIONS, "nosniff")
        .body(body)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)
}

pub(super) async fn open(
    roots: &MediaRoots,
    relative: &str,
) -> Result<(File, std::fs::Metadata), StatusCode> {
    let root = roots.local.as_deref().ok_or(StatusCode::NOT_FOUND)?;
    let path = relative
        .strip_prefix(super::DOWNLOAD_PREFIX)
        .unwrap_or(relative);
    match open_under(root, path).await {
        Err(StatusCode::NOT_FOUND) if relative.starts_with(super::DOWNLOAD_PREFIX) => {
            let archive = roots.archive.as_deref().ok_or(StatusCode::NOT_FOUND)?;
            open_under(archive, path).await
        }
        result => result,
    }
}

async fn open_under(
    root: &FilePath,
    relative: &str,
) -> Result<(File, std::fs::Metadata), StatusCode> {
    let relative = FilePath::new(relative);
    if !relative
        .components()
        .all(|part| matches!(part, Component::Normal(_)))
    {
        return Err(StatusCode::NOT_FOUND);
    }
    let root = fs::canonicalize(root).await.map_err(file_error)?;
    let path = fs::canonicalize(root.join(relative))
        .await
        .map_err(file_error)?;
    if !path.starts_with(&root) || !fs::metadata(&path).await.map_err(file_error)?.is_file() {
        return Err(StatusCode::NOT_FOUND);
    }
    let file = File::open(path).await.map_err(file_error)?;
    let metadata = file.metadata().await.map_err(file_error)?;
    Ok((file, metadata))
}

fn file_error(error: std::io::Error) -> StatusCode {
    match error.kind() {
        ErrorKind::NotFound | ErrorKind::NotADirectory => StatusCode::NOT_FOUND,
        _ => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

fn parse_range(value: &str, size: u64) -> Option<Result<Range<u64>, ()>> {
    let (unit, bytes) = value.split_once('=')?;
    if !unit.eq_ignore_ascii_case("bytes") {
        return None;
    }
    let (start, end) = bytes.split_once('-')?;
    if start.is_empty() {
        let suffix = end.parse::<u64>().ok()?;
        return Some(if suffix == 0 || size == 0 {
            Err(())
        } else {
            Ok(size.saturating_sub(suffix)..size)
        });
    }
    let start = start.parse::<u64>().ok()?;
    let end = if end.is_empty() {
        size
    } else {
        let last = end.parse::<u64>().ok()?;
        if last < start {
            return None;
        }
        last.saturating_add(1).min(size)
    };
    Some(if start < end { Ok(start..end) } else { Err(()) })
}

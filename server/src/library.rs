use std::collections::HashMap;
use std::path::{Path as FilePath, PathBuf};

use axum::{
    Extension, Json, Router,
    extract::{DefaultBodyLimit, Path, State},
    http::{HeaderMap, StatusCode, header},
    response::IntoResponse,
    routing::{get, post},
};
use sqlx::{PgPool, Postgres, Transaction, types::JsonValue};

use crate::session::authenticated_username;

pub(crate) mod imports;
mod media;
mod scan;

pub(crate) use scan::import_at_startup;

const DOWNLOAD_PREFIX: &str = "/downloads/";
const STAGING_DIR: &str = ".slopify-staging";

#[derive(Clone)]
pub(crate) struct MediaRoots {
    pub local: Option<PathBuf>,
    pub downloads: Option<PathBuf>,
}

impl MediaRoots {
    fn resolve<'a>(&self, path: &'a str) -> Option<(&FilePath, &'a str)> {
        if let Some(relative) = path.strip_prefix(DOWNLOAD_PREFIX) {
            Some((self.downloads.as_deref()?, relative))
        } else {
            Some((self.local.as_deref()?, path))
        }
    }
}

pub(crate) fn routes(roots: MediaRoots) -> Router<PgPool> {
    Router::new()
        .route(
            "/library/search",
            post(search).layer(DefaultBodyLimit::max(2048)),
        )
        .route("/library/albums", get(albums))
        .route("/library/albums/{id}/tracks", get(tracks))
        .route("/library/albums/{id}/cover", get(media::cover))
        .route("/library/tracks/{id}/audio", get(media::audio))
        .layer(Extension(roots))
}

async fn artist_id(tx: &mut Transaction<'_, Postgres>, name: &str) -> Result<i64, sqlx::Error> {
    sqlx::query_scalar(
        "INSERT INTO artists (name) VALUES ($1)
         ON CONFLICT (name) DO UPDATE SET name = EXCLUDED.name
         RETURNING id",
    )
    .bind(name)
    .fetch_one(&mut **tx)
    .await
}

async fn albums(
    State(pool): State<PgPool>,
    headers: HeaderMap,
) -> Result<impl IntoResponse, StatusCode> {
    authenticated_username(&pool, &headers).await?;
    let albums: Vec<JsonValue> = sqlx::query_scalar(
        "SELECT jsonb_build_object(
             'id', albums.id, 'title', albums.title,
             'artist', artists.name, 'release_year', albums.release_year,
             'has_cover', albums.cover_path IS NOT NULL
         )
         FROM albums JOIN artists ON artists.id = albums.artist_id
         ORDER BY artists.name, albums.release_year, albums.title, albums.id",
    )
    .fetch_all(&pool)
    .await
    .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    Ok(([(header::CACHE_CONTROL, "no-store")], Json(albums)))
}

async fn tracks(
    State(pool): State<PgPool>,
    Path(album_id): Path<i64>,
    headers: HeaderMap,
) -> Result<impl IntoResponse, StatusCode> {
    authenticated_username(&pool, &headers).await?;
    let tracks: JsonValue = sqlx::query_scalar(
        "SELECT COALESCE((
             SELECT jsonb_agg(jsonb_build_object(
                 'id', tracks.id, 'title', tracks.title, 'track_number', tracks.track_number
             ) ORDER BY tracks.track_number)
             FROM tracks WHERE tracks.album_id = albums.id
         ), '[]'::jsonb)
         FROM albums WHERE albums.id = $1",
    )
    .bind(album_id)
    .fetch_optional(&pool)
    .await
    .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
    .ok_or(StatusCode::NOT_FOUND)?;
    Ok(([(header::CACHE_CONTROL, "no-store")], Json(tracks)))
}

fn search_query(fields: &HashMap<String, String>) -> Result<&str, StatusCode> {
    let query = fields.get("query").map(|query| query.trim()).unwrap_or("");
    if !(1..=150).contains(&query.chars().count()) || query.chars().any(char::is_control) {
        return Err(StatusCode::UNPROCESSABLE_ENTITY);
    }
    Ok(query)
}

async fn search(
    State(pool): State<PgPool>,
    headers: HeaderMap,
    Json(fields): Json<HashMap<String, String>>,
) -> Result<impl IntoResponse, StatusCode> {
    authenticated_username(&pool, &headers).await?;
    let songs = matching_songs(&pool, search_query(&fields)?)
        .await
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    Ok(([(header::CACHE_CONTROL, "no-store")], Json(songs)))
}

async fn matching_songs(pool: &PgPool, query: &str) -> Result<Vec<JsonValue>, sqlx::Error> {
    sqlx::query_scalar(
        "SELECT song || jsonb_build_object('providers', ARRAY(
             SELECT DISTINCT provider FROM track_sources WHERE track_id = m.id ORDER BY provider
         )) FROM (
            SELECT t.id, nullif(strpos(lower(t.title), lower($1)), 0) AS hit,
                   r.name, a.release_year, a.id AS album, t.track_number
            FROM tracks t JOIN albums a ON a.id=t.album_id JOIN artists r ON r.id=a.artist_id
            WHERE strpos(lower(t.title), lower($1)) > 0 OR strpos(lower(a.title), lower($1)) > 0
               OR strpos(lower(r.name), lower($1)) > 0
            ORDER BY hit, r.name, a.release_year, a.id, t.track_number LIMIT 100
         ) m JOIN library_songs USING (id)
         ORDER BY m.hit, m.name, m.release_year, m.album, m.track_number",
    )
    .bind(query)
    .fetch_all(pool)
    .await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn library_search(pool: PgPool) {
        sqlx::raw_sql(
            "INSERT INTO artists(name) VALUES ('Артист');
             INSERT INTO albums(artist_id,title,release_year) VALUES (1,'Album',2025);
             INSERT INTO tracks(album_id,title,track_number,audio_path)
             SELECT 1,'Song '||i,i,'path'||i FROM generate_series(1,101) i;
             INSERT INTO track_sources (track_id, provider, external_id, is_audio, is_metadata)
             VALUES (101, 'youtube', 'video', true, false), (101, 'yandex_music', 'track', false, true);",
        )
        .execute(&pool)
        .await
        .unwrap();
        for query in ["артист", "LBUM", "song"] {
            assert_eq!(matching_songs(&pool, query).await.unwrap().len(), 100);
        }
        let songs = matching_songs(&pool, "SONG 101").await.unwrap();
        assert_eq!(songs.len(), 1);
        assert_eq!(songs[0]["album"]["id"], 1);
        assert_eq!(
            songs[0]["providers"],
            JsonValue::from(vec!["yandex_music", "youtube"])
        );
        assert!(
            matching_songs(&pool, "Song 99").await.unwrap()[0]["providers"]
                .as_array()
                .unwrap()
                .is_empty()
        );
        assert!(matching_songs(&pool, "%").await.unwrap().is_empty());
    }
}

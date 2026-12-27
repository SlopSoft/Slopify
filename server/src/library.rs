use std::collections::HashMap;
use std::path::PathBuf;

use axum::{
    Extension, Json, Router,
    extract::{DefaultBodyLimit, Path, State},
    http::{HeaderMap, StatusCode, header},
    response::IntoResponse,
    routing::{get, post},
};
use sqlx::{PgPool, types::JsonValue};

use crate::session::authenticated_username;

mod edit;
pub(crate) mod external;
pub(crate) mod imports;
pub(crate) use edit::recover;

static PUBLICATION: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());
mod media;
mod scan;

pub(crate) use scan::import_at_startup;

const DOWNLOAD_PREFIX: &str = "/downloads/";
const STAGING_DIR: &str = ".slopify-staging";

#[derive(Clone)]
pub(crate) struct MediaRoots {
    pub local: Option<PathBuf>,
    pub archive: Option<PathBuf>,
}

pub(crate) fn routes(roots: MediaRoots) -> Router<PgPool> {
    Router::new()
        .route(
            "/library/search",
            post(search).layer(DefaultBodyLimit::max(2048)),
        )
        .route("/library/artists/{id}/photo", get(media::artist_photo))
        .route("/library/albums", get(albums))
        .route(
            "/library/albums/{id}/edit",
            post(edit::save).layer(DefaultBodyLimit::max(8 * 1024 * 1024)),
        )
        .route("/library/albums/{id}/tracks", get(tracks))
        .route("/library/albums/{id}/cover", get(media::cover))
        .route("/library/tracks/{id}/audio", get(media::audio))
        .layer(Extension(roots))
}

async fn albums(
    State(pool): State<PgPool>,
    headers: HeaderMap,
) -> Result<impl IntoResponse, StatusCode> {
    authenticated_username(&pool, &headers).await?;
    let albums = catalog_albums(&pool)
        .await
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    Ok(([(header::CACHE_CONTROL, "no-store")], Json(albums)))
}

async fn catalog_albums(pool: &PgPool) -> Result<Vec<JsonValue>, sqlx::Error> {
    sqlx::query_scalar(
        "WITH credits AS (
             SELECT DISTINCT album_id, artist_id FROM track_credits
         ), images AS (
             SELECT c.album_id,
                    jsonb_agg(r.name ORDER BY r.name) FILTER (WHERE ar.artist_id IS NULL) AS guests,
                    jsonb_object_agg(r.name, r.id) FILTER (WHERE p.jpeg IS NOT NULL) AS photos
             FROM credits c JOIN artists r ON r.id=c.artist_id
             LEFT JOIN album_artists ar USING (album_id,artist_id)
             LEFT JOIN artist_photos p USING (artist_id)
             GROUP BY c.album_id
         )
         SELECT album || jsonb_build_object('artist_photos', COALESCE(photos, '{}'::jsonb),
                                            'guest_artists', COALESCE(guests, '[]'::jsonb))
         FROM library_albums JOIN albums USING (id) JOIN images ON images.album_id=albums.id
         WHERE EXISTS (SELECT FROM tracks WHERE album_id=albums.id)
         ORDER BY artist_credit, release_year, title, id",
    )
    .fetch_all(pool)
    .await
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
                 'id', tracks.id, 'title', tracks.title, 'track_number', tracks.track_number,
                 'artists', tracks.track_artists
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
                   a.artist_credit AS name, a.release_year, a.id AS album, t.track_number
            FROM tracks t JOIN albums a ON a.id=t.album_id
            WHERE strpos(lower(t.title), lower($1)) > 0 OR strpos(lower(a.title), lower($1)) > 0
               OR strpos(lower(array_to_string(t.track_artists, ', ')), lower($1)) > 0
               OR strpos(lower(a.artist_credit), lower($1)) > 0
               OR EXISTS (SELECT FROM album_artists ar JOIN artists r ON r.id=ar.artist_id
                          WHERE ar.album_id=a.id AND strpos(lower(r.name), lower($1)) > 0)
            ORDER BY hit, a.artist_credit, a.release_year, a.id, t.track_number LIMIT 100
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
    async fn unify_featured_tracks(pool: PgPool) {
        sqlx::raw_sql(
            "INSERT INTO albums(artist_credit,title,release_year)
             VALUES ('Artist','Album',2025),('Artist, Guest','Album',2025),('Artist, Other','Album',2025);
             INSERT INTO tracks(album_id,title,track_number,audio_path)
             VALUES (1,'Solo',1,'solo.mp3'),(2,'Duet',2,'duet.mp3'),(3,'Other',3,'other.mp3');
             INSERT INTO track_sources(provider, external_id,track_id,is_audio,is_metadata)
             SELECT 'yandex_music',id::text,id,true,true FROM tracks;
             INSERT INTO media_imports(import_key,artist,title,release_year,album,track_number,yandex_id,yandex_audio,artists)
             SELECT 'yandex:'||t.id||CASE WHEN t.id=3 THEN '-20' ELSE '-10' END, a.artist_credit,
                    t.title,a.release_year,a.title,t.track_number,t.id::text,true,string_to_array(a.artist_credit,', ')
             FROM tracks t JOIN albums a ON a.id=t.album_id;
             INSERT INTO accounts(username,password_hash) VALUES ('alice','x');
             INSERT INTO playlists(owner_id,name) VALUES (1,'List');
             INSERT INTO playlist_tracks(playlist_id,track_id) VALUES (1,2);",
        ).execute(&pool).await.unwrap();
        for _ in 0..2 {
            sqlx::raw_sql(include_str!("../migrations/0018_unify_featured_tracks.sql"))
                .execute(&pool)
                .await
                .unwrap();
            let ids: Vec<i64> = sqlx::query_scalar("SELECT album_id FROM tracks ORDER BY id")
                .fetch_all(&pool)
                .await
                .unwrap();
            assert_eq!(ids, [1, 1, 3]);
            let entry: (i64, String, Vec<String>) = sqlx::query_as(
                "SELECT t.id,t.audio_path,t.track_artists FROM playlist_tracks p JOIN tracks t ON p.track_id=t.id",
            ).fetch_one(&pool).await.unwrap();
            assert_eq!(
                entry,
                (2, "duet.mp3".into(), vec!["Artist".into(), "Guest".into()])
            );
            let songs = matching_songs(&pool, "guest").await.unwrap();
            assert_eq!(songs.len(), 1);
            assert_eq!(songs[0]["album"]["artist"], "Artist");
            assert_eq!(songs[0]["artists"][1], "Guest");
        }
    }

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn library_search(pool: PgPool) {
        sqlx::raw_sql(
            "INSERT INTO artists(name) VALUES ('Артист');
             INSERT INTO albums(artist_credit,title,release_year) VALUES ('Артист','Album',2025);
             INSERT INTO album_artists VALUES (1,1,1);
             INSERT INTO tracks(album_id,title,track_number,audio_path)
             SELECT 1,'Song '||i,i,'path'||i FROM generate_series(1,101) i;
             INSERT INTO track_sources (track_id, provider, external_id, is_audio, is_metadata)
             VALUES (101, 'youtube_music', 'video', true, false), (101, 'yandex_music', 'track', false, true);",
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
            JsonValue::from(vec!["yandex_music", "youtube_music"])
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

use super::*;

#[derive(sqlx::FromRow)]
struct Track {
    artist: String,
    title: String,
    album: String,
    cached: Option<JsonValue>,
}

async fn lookup(pool: &PgPool, id: i64) -> Result<Track, StatusCode> {
    sqlx::query_as(
        "SELECT credit.artist, t.title, a.title AS album, l.lyrics AS cached
         FROM tracks t JOIN albums a ON a.id=t.album_id
         CROSS JOIN LATERAL (SELECT COALESCE(NULLIF(array_to_string(t.track_artists, ', '), ''), a.artist_credit) AS artist) credit
         LEFT JOIN track_lyrics l ON l.track_id=t.id AND l.artist=credit.artist
            AND l.title=t.title AND l.album=a.title
            AND (l.lyrics <> 'null'::jsonb OR l.fetched_at > now() - interval '1 day')
         WHERE t.id=$1",
    )
    .bind(id)
    .fetch_optional(pool)
    .await
    .map_err(|_| INTERNAL)?
    .ok_or(StatusCode::NOT_FOUND)
}

async fn store(
    pool: &PgPool,
    id: i64,
    track: &Track,
    lyrics: &JsonValue,
) -> Result<(), StatusCode> {
    sqlx::query(
        "INSERT INTO track_lyrics(track_id,artist,title,album,lyrics) VALUES ($1,$2,$3,$4,$5)
         ON CONFLICT (track_id) DO UPDATE SET artist=$2,title=$3,album=$4,lyrics=$5,fetched_at=now()",
    )
    .bind(id)
    .bind(&track.artist)
    .bind(&track.title)
    .bind(&track.album)
    .bind(lyrics)
    .execute(pool)
    .await
    .map_err(|_| INTERNAL)?;
    Ok(())
}

pub(super) async fn get(
    State(pool): State<PgPool>,
    Extension(imports): Extension<Arc<Imports>>,
    Path(id): Path<i64>,
    headers: HeaderMap,
) -> Result<impl IntoResponse, StatusCode> {
    authenticated_username(&pool, &headers).await?;
    let track = lookup(&pool, id).await?;
    let value = if let Some(cached) = track.cached {
        cached
    } else {
        let _permit = imports.lyrics.try_acquire().map_err(busy)?;
        let mut request = Request::new(proto::LyricsRequest {
            artist: track.artist.clone(),
            title: track.title.clone(),
            album: track.album.clone(),
        });
        request.set_timeout(SEARCH_TIMEOUT);
        let result = timeout(SEARCH_TIMEOUT, imports.downloader.clone().lyrics(request))
            .await
            .map_err(|_| StatusCode::GATEWAY_TIMEOUT)?
            .map_err(upstream)?
            .into_inner();
        let value = if result.text.is_empty() {
            JsonValue::Null
        } else {
            JsonValue::Object(
                [
                    ("text".into(), result.text.into()),
                    ("synced".into(), result.synced.into()),
                    ("duration".into(), result.duration.into()),
                ]
                .into_iter()
                .collect(),
            )
        };
        store(&pool, id, &track, &value).await?;
        value
    };
    Ok(([(header::CACHE_CONTROL, "no-store")], Json(value)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn cache_tracks_metadata_and_expires_misses(pool: PgPool) {
        sqlx::raw_sql(
            "INSERT INTO albums(artist_credit,title,release_year) VALUES ('Artist','Album',2025);
             INSERT INTO tracks(album_id,title,track_number,audio_path) VALUES (1,'Track',1,'song.mp3');",
        ).execute(&pool).await.unwrap();
        let track = lookup(&pool, 1).await.unwrap();
        assert_eq!(track.cached, None);
        store(&pool, 1, &track, &JsonValue::Null).await.unwrap();
        assert_eq!(
            lookup(&pool, 1).await.unwrap().cached,
            Some(JsonValue::Null)
        );
        sqlx::query("UPDATE track_lyrics SET fetched_at=now()-interval '2 days'")
            .execute(&pool)
            .await
            .unwrap();
        assert_eq!(lookup(&pool, 1).await.unwrap().cached, None);
        let text = JsonValue::from("line");
        store(&pool, 1, &track, &text).await.unwrap();
        assert_eq!(lookup(&pool, 1).await.unwrap().cached, Some(text));
        sqlx::query("UPDATE tracks SET title='New'")
            .execute(&pool)
            .await
            .unwrap();
        assert_eq!(lookup(&pool, 1).await.unwrap().cached, None);
    }
}

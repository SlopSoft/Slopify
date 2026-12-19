use super::*;

pub(super) const LIMIT: usize = 512 * 1024;
const LOOKUP_TIMEOUT: Duration = Duration::from_secs(30);

#[derive(sqlx::FromRow)]
struct Artist {
    id: i64,
    name: String,
    title: String,
    album: String,
    yandex_track: Option<String>,
    video_id: Option<String>,
}

async fn pending(pool: &PgPool) -> Result<Option<Artist>, sqlx::Error> {
    sqlx::query_as(
        "SELECT r.id, r.name, song.* FROM (
             SELECT a.id, a.name FROM artists a LEFT JOIN artist_photos p ON p.artist_id=a.id
             WHERE p.jpeg IS NULL AND (p.checked_at IS NULL OR p.checked_at < now() - interval '1 day')
               AND EXISTS (SELECT FROM album_artists ar JOIN tracks t ON t.album_id=ar.album_id
                           WHERE ar.artist_id=a.id)
             ORDER BY p.checked_at NULLS FIRST, a.id DESC LIMIT 1
         ) r
         CROSS JOIN LATERAL (
             SELECT t.title, a.title AS album, y.external_id AS yandex_track, v.external_id AS video_id
             FROM album_artists ar JOIN albums a ON a.id=ar.album_id JOIN tracks t ON t.album_id=a.id
             LEFT JOIN track_sources y ON y.track_id=t.id AND y.provider='yandex_music'
             LEFT JOIN track_sources v ON v.track_id=t.id AND v.provider='youtube_music'
             WHERE ar.artist_id=r.id
             ORDER BY (y.external_id IS NOT NULL) DESC, (v.external_id IS NOT NULL) DESC,
                      a.release_year DESC, a.id DESC, t.track_number LIMIT 1
         ) song",
    )
    .fetch_optional(pool)
    .await
}

async fn fetch(
    client: &mut DownloaderClient<Channel>,
    artist: Artist,
) -> Result<Option<Vec<u8>>, StatusCode> {
    let mut request = Request::new(proto::ArtistPhotoRequest {
        artist: artist.name,
        title: artist.title,
        album: artist.album,
        yandex_track: artist
            .yandex_track
            .filter(|id| catalog_id(id))
            .unwrap_or_default(),
        video_id: artist
            .video_id
            .filter(|id| video_id(id))
            .unwrap_or_default(),
    });
    request.set_timeout(LOOKUP_TIMEOUT);
    let bytes = timeout(LOOKUP_TIMEOUT, client.artist_photo(request))
        .await
        .map_err(|_| StatusCode::GATEWAY_TIMEOUT)?
        .map_err(upstream)?
        .into_inner()
        .jpeg;
    Ok((bytes.len() <= LIMIT && bytes.starts_with(&[0xff, 0xd8, 0xff])).then_some(bytes))
}

pub(super) async fn run(pool: PgPool, client: DownloaderClient<Channel>) {
    let mut client = client.max_decoding_message_size(LIMIT + 16);
    loop {
        let delay = match pending(&pool).await {
            Ok(Some(artist)) => {
                let id = artist.id;
                let Ok(jpeg) = fetch(&mut client, artist).await else {
                    tokio::time::sleep(Duration::from_secs(60)).await;
                    continue;
                };
                if let Err(error) = sqlx::query(
                    "INSERT INTO artist_photos(artist_id,jpeg) VALUES ($1,$2)
                     ON CONFLICT (artist_id) DO UPDATE SET jpeg=$2,checked_at=now()
                     WHERE artist_photos.jpeg IS NULL",
                )
                .bind(id)
                .bind(jpeg)
                .execute(&pool)
                .await
                {
                    eprintln!("Cannot store artist photo: {error}");
                }
                3
            }
            Ok(None) => 30,
            Err(error) => {
                eprintln!("Cannot select artist for photo lookup: {error}");
                60
            }
        };
        tokio::time::sleep(Duration::from_secs(delay)).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn lookup_uses_recording_ids_and_retries_only_misses(pool: PgPool) {
        sqlx::raw_sql(
            "INSERT INTO albums(artist_credit,title,release_year) VALUES ('One, Two','Album',2025);
             SELECT index_album_artists(1,ARRAY['One','Two']);
             INSERT INTO tracks(album_id,title,track_number,audio_path) VALUES (1,'Track',1,'song.mp3');
             INSERT INTO track_sources(provider,external_id,track_id)
             VALUES ('yandex_music','42',1),('youtube_music','abcdefghijk',1);",
        ).execute(&pool).await.unwrap();
        let artist = pending(&pool).await.unwrap().unwrap();
        assert_eq!(artist.yandex_track.as_deref(), Some("42"));
        assert_eq!(artist.video_id.as_deref(), Some("abcdefghijk"));
        sqlx::raw_sql(
            "INSERT INTO artist_photos(artist_id,jpeg) VALUES (1,decode('ffd8ff','hex')),(2,NULL);",
        )
        .execute(&pool)
        .await
        .unwrap();
        assert!(pending(&pool).await.unwrap().is_none());
        let albums = crate::library::catalog_albums(&pool).await.unwrap();
        let photos = albums[0]["artist_photos"].as_object().unwrap();
        assert_eq!(photos.len(), 1);
        assert_eq!(photos["One"], 1);
        sqlx::query("UPDATE artist_photos SET checked_at=now()-interval '2 days'")
            .execute(&pool)
            .await
            .unwrap();
        assert_eq!(pending(&pool).await.unwrap().unwrap().id, 2);
    }
}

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

async fn pending(pool: &PgPool, after: i64) -> Result<Option<Artist>, sqlx::Error> {
    sqlx::query_as(
        "SELECT r.id, r.name, song.* FROM (
             SELECT a.id, a.name FROM artists a LEFT JOIN artist_photos p ON p.artist_id=a.id
             WHERE a.id > $1 AND p.jpeg IS NULL
               AND EXISTS (SELECT FROM album_artists ar JOIN tracks t ON t.album_id=ar.album_id
                           WHERE ar.artist_id=a.id)
             ORDER BY a.id LIMIT 1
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
    .bind(after)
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

pub(super) async fn run(
    pool: PgPool,
    client: DownloaderClient<Channel>,
    mut updates: mpsc::Receiver<()>,
) {
    let mut client = client.max_decoding_message_size(LIMIT + 16);
    // Startup scans and track publication are serialized. Visit each ID once per run,
    // even when a provider has no photo or a request fails.
    let mut after = 0;
    loop {
        match pending(&pool, after).await {
            Ok(Some(artist)) => {
                after = artist.id;
                let jpeg = match fetch(&mut client, artist).await {
                    Ok(Some(jpeg)) => jpeg,
                    Ok(None) => continue,
                    Err(status) => {
                        eprintln!("Cannot fetch photo for artist {after}: {status}");
                        continue;
                    }
                };
                if let Err(error) = sqlx::query(
                    "INSERT INTO artist_photos(artist_id,jpeg) VALUES ($1,$2)
                     ON CONFLICT (artist_id) DO UPDATE SET jpeg=$2,checked_at=now()
                     WHERE artist_photos.jpeg IS NULL",
                )
                .bind(after)
                .bind(jpeg)
                .execute(&pool)
                .await
                {
                    eprintln!("Cannot store artist photo: {error}");
                }
                continue;
            }
            Ok(None) => {}
            Err(error) => eprintln!("Cannot select artist for photo lookup: {error}"),
        }
        if updates.recv().await.is_none() {
            return;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn scan_and_import_skip_saved_photos_and_already_visited_artists(pool: PgPool) {
        sqlx::raw_sql(
            "INSERT INTO albums(artist_credit,title,release_year) VALUES ('One, Two','Album',2025);
             SELECT index_album_artists(1,ARRAY['One','Two']);
             INSERT INTO tracks(album_id,title,track_number,audio_path) VALUES (1,'Track',1,'song.mp3');
             INSERT INTO track_sources(provider,external_id,track_id)
             VALUES ('yandex_music','42',1),('youtube_music','abcdefghijk',1);",
        ).execute(&pool).await.unwrap();
        let artist = pending(&pool, 0).await.unwrap().unwrap();
        assert_eq!(artist.yandex_track.as_deref(), Some("42"));
        assert_eq!(artist.video_id.as_deref(), Some("abcdefghijk"));
        sqlx::raw_sql(
            "INSERT INTO artist_photos(artist_id,jpeg) VALUES (1,decode('ffd8ff','hex')),(2,NULL);",
        )
        .execute(&pool)
        .await
        .unwrap();
        let missing = pending(&pool, 0).await.unwrap().unwrap();
        assert_eq!(missing.id, 2);
        assert!(pending(&pool, missing.id).await.unwrap().is_none());
        let albums = crate::library::catalog_albums(&pool).await.unwrap();
        let photos = albums[0]["artist_photos"].as_object().unwrap();
        assert_eq!(photos.len(), 1);
        assert_eq!(photos["One"], 1);
        sqlx::raw_sql(
            "INSERT INTO tracks(album_id,title,track_number,audio_path) VALUES (1,'Second',2,'two.mp3');",
        ).execute(&pool).await.unwrap();
        assert!(pending(&pool, missing.id).await.unwrap().is_none());
        sqlx::raw_sql(
            "INSERT INTO albums(artist_credit,title,release_year) VALUES ('Three','Single',2026);
             SELECT index_album_artists(2,ARRAY['Three']);
             INSERT INTO tracks(album_id,title,track_number,audio_path) VALUES (2,'New',1,'new.mp3');",
        ).execute(&pool).await.unwrap();
        let new_artist = pending(&pool, missing.id).await.unwrap().unwrap();
        assert_eq!(new_artist.name, "Three");
        assert!(pending(&pool, new_artist.id).await.unwrap().is_none());
    }
}

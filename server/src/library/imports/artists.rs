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

async fn pending(pool: &PgPool, track: Option<i64>) -> Result<Vec<Artist>, sqlx::Error> {
    sqlx::query_as(
        "SELECT DISTINCT ON (r.id) r.id, r.name, t.title, a.title AS album,
                y.external_id AS yandex_track, v.external_id AS video_id
         FROM track_credits c JOIN artists r ON r.id=c.artist_id
         JOIN tracks t ON t.id=c.track_id JOIN albums a ON a.id=c.album_id
         LEFT JOIN artist_photos p ON p.artist_id=r.id
         LEFT JOIN track_sources y ON y.track_id=t.id AND y.provider='yandex_music'
         LEFT JOIN track_sources v ON v.track_id=t.id AND v.provider='youtube_music'
         WHERE p.jpeg IS NULL AND ($1::bigint IS NULL OR t.id=$1)
         ORDER BY r.id, (cardinality(t.track_artists)=0 OR r.name=ANY(t.track_artists)) DESC,
                  (y.external_id IS NOT NULL) DESC, (v.external_id IS NOT NULL) DESC,
                  a.release_year DESC, a.id DESC, t.track_number",
    )
    .bind(track)
    .fetch_all(pool)
    .await
}

async fn fetch(
    client: &mut DownloaderClient<Channel>,
    artist: Artist,
) -> Result<Option<Vec<u8>>, StatusCode> {
    let photo = proto::ArtistPhotoRequest {
        artist_id: artist.id,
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
    };
    // The downloader may still be starting when the catalog scan finishes.
    let mut delay = 1;
    let bytes = loop {
        let mut request = Request::new(photo.clone());
        request.set_timeout(LOOKUP_TIMEOUT);
        match timeout(LOOKUP_TIMEOUT, client.artist_photo(request)).await {
            Ok(Ok(response)) => break response.into_inner().jpeg,
            Ok(Err(error)) if error.code() == Code::Unavailable && delay <= 8 => {
                tokio::time::sleep(Duration::from_secs(delay)).await;
                delay *= 2;
            }
            Ok(Err(error)) => return Err(upstream(error)),
            Err(_) => return Err(StatusCode::GATEWAY_TIMEOUT),
        }
    };
    Ok((bytes.len() <= LIMIT && bytes.starts_with(&[0xff, 0xd8, 0xff])).then_some(bytes))
}

pub(super) async fn run(
    pool: PgPool,
    client: DownloaderClient<Channel>,
    mut updates: mpsc::Receiver<i64>,
) {
    let mut client = client.max_decoding_message_size(LIMIT + 16);
    let mut track = None;
    loop {
        match pending(&pool, track).await {
            Ok(artists) => {
                for artist in artists {
                    let id = artist.id;
                    let Ok(Some(jpeg)) =
                        crate::logging::action_with(fetch(&mut client, artist), |result| {
                            let detail = match result {
                                Ok(Some(jpeg)) => format!("found=true bytes={}", jpeg.len()),
                                Ok(None) => "found=false".into(),
                                Err(status) => format!("code={}", status.as_u16()),
                            };
                            format!("fetch_artist_photo artist_id={id} {detail}")
                        })
                        .await
                    else {
                        continue;
                    };
                    if let Err(error) = crate::logging::action(
                        format!("store_artist_photo artist_id={id}"),
                        sqlx::query(
                            "INSERT INTO artist_photos(artist_id,jpeg) VALUES ($1,$2)
                         ON CONFLICT (artist_id) DO UPDATE SET jpeg=$2,checked_at=now()
                         WHERE artist_photos.jpeg IS NULL",
                        )
                        .bind(id)
                        .bind(jpeg)
                        .execute(&pool),
                    )
                    .await
                    {
                        crate::logging::log!("Cannot store artist photo artist_id={id}: {error}");
                    }
                }
            }
            Err(error) => crate::logging::log!("Cannot select artist for photo lookup: {error}"),
        }
        track = updates.recv().await;
        if track.is_none() {
            return;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn scan_and_import_include_guests_and_retry_only_missing_photos(pool: PgPool) {
        sqlx::raw_sql(
            "INSERT INTO albums(artist_credit,title,release_year) VALUES ('One, Two','Album',2025);
             SELECT index_album_artists(1,ARRAY['One','Two']);
             INSERT INTO tracks(album_id,title,track_number,audio_path) VALUES (1,'Track',1,'song.mp3');
             INSERT INTO track_sources(provider,external_id,track_id)
             VALUES ('yandex_music','42',1),('youtube_music','abcdefghijk',1);",
        ).execute(&pool).await.unwrap();
        let artists = pending(&pool, None).await.unwrap();
        assert_eq!(artists.len(), 2);
        let artist = &artists[0];
        assert_eq!(artist.yandex_track.as_deref(), Some("42"));
        assert_eq!(artist.video_id.as_deref(), Some("abcdefghijk"));
        sqlx::raw_sql(
            "INSERT INTO artist_photos(artist_id,jpeg) VALUES (1,decode('ffd8ff','hex')),(2,NULL);",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::raw_sql(
            "INSERT INTO tracks(album_id,title,track_number,audio_path,track_artists)
             VALUES (1,'Duet',2,'two.mp3',ARRAY['One','Two','Guest, Jr.']);",
        )
        .execute(&pool)
        .await
        .unwrap();
        let missing = pending(&pool, Some(2)).await.unwrap();
        assert_eq!(missing.len(), 2);
        assert_eq!(missing[0].name, "Two");
        assert_eq!(missing[1].name, "Guest, Jr.");
        let scan = pending(&pool, None).await.unwrap();
        assert_eq!(scan.len(), 2);
        assert_eq!(scan[1].title, "Duet");
        sqlx::query("INSERT INTO artist_photos(artist_id,jpeg) VALUES ($1,decode('ffd8ff','hex'))")
            .bind(missing[1].id)
            .execute(&pool)
            .await
            .unwrap();
        let albums = crate::library::catalog_albums(&pool).await.unwrap();
        assert_eq!(albums[0]["guest_artists"][0], "Guest, Jr.");
        assert_eq!(albums[0]["artists"].as_array().unwrap().len(), 2);
        let photos = albums[0]["artist_photos"].as_object().unwrap();
        assert_eq!(photos.len(), 2);
        assert_eq!(photos["One"], 1);
        assert_eq!(photos["Guest, Jr."], missing[1].id);
        assert_eq!(pending(&pool, Some(2)).await.unwrap().len(), 1);
    }
}

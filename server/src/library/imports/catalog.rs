use super::*;

pub(super) async fn linked_album(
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

pub(in crate::library) async fn download_paths(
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

pub(super) async fn existing_import(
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

pub(super) async fn reserve(pool: &PgPool, id: &str, single: &Single) -> Result<(), StatusCode> {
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

    Ok(())
}

pub(super) async fn index_single(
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
pub(super) async fn link_source(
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

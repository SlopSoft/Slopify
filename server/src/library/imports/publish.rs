use super::*;

use super::catalog::{index_single, linked_album};
mod files;

pub(super) async fn import_track(
    pool: &PgPool,
    imports: &Arc<Imports>,
    id: &str,
    account_id: i64,
    updates: &Updates,
) -> Result<(i64, JsonValue), StatusCode> {
    {
        let _guard = crate::library::PUBLICATION.lock().await;
        if let Some(album) = existing_album(pool, imports, id).await? {
            return Ok(album);
        }
    }
    let prepared = prepare_track(pool, imports, id, account_id, Some(updates)).await?;
    let single = prepared.metadata()?;
    // Another request may have published the same recording while we downloaded.
    let _guard = crate::library::PUBLICATION.lock().await;
    if let Some(album) = existing_album(pool, imports, id).await? {
        return Ok(album);
    }
    if let Some(key) = &single.yandex_id
        && let Some(album) = linked_album(pool, "yandex_music", key)
            .await
            .map_err(internal)?
    {
        return Ok(album);
    }
    single.validate_source(id)?;
    let stage = imports.root.join(STAGING_DIR).join(id);
    reset_staging(&stage).await.map_err(internal)?;
    fs::create_dir(&stage).await.map_err(internal)?;
    let result = publish_track(pool, &imports.root, id, &stage, &prepared.directory, single).await;
    if let Err(error) = reset_staging(&stage).await {
        internal(error);
    }
    result
}

async fn existing_album(
    pool: &PgPool,
    imports: &Imports,
    id: &str,
) -> Result<Option<(i64, JsonValue)>, StatusCode> {
    let (provider, external) =
        yandex_ids(id).map_or(("youtube_music", id), |(track, _)| ("yandex_music", track));
    if let Some(album) = linked_album(pool, provider, external)
        .await
        .map_err(internal)?
    {
        return Ok(Some(album));
    }
    if let Some(single) = existing_import(pool, imports, id).await? {
        return index_single(pool, &imports.root, id, &single)
            .await
            .map(Some);
    }

    Ok(None)
}

async fn publish_track(
    pool: &PgPool,
    root: &FilePath,
    id: &str,
    stage: &FilePath,
    prepared: &FilePath,
    single: &Single,
) -> Result<(i64, JsonValue), StatusCode> {
    let files = files::stage(root, stage, prepared, single).await?;
    // The durable reservation lets the startup scan recover an installed file
    // even if the process stops before the indexing transaction commits.
    catalog::reserve(pool, id, single).await?;
    files.install().await?;
    index_single(pool, root, id, single).await
}

#[cfg(test)]
mod tests;

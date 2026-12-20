use std::{
    fs::{self, File},
    io::{self, ErrorKind},
    os::unix::fs::MetadataExt,
    path::{Component, Path},
};

use super::{CONFLICT, Edit, INTERNAL, INVALID, PgPool, STAGING_DIR, StatusCode, db, relative};
use crate::library::{
    media::cover_mime,
    scan::{check_cover, check_mp3},
};
use id3::{
    Tag, TagLike, Version,
    frame::{Picture, PictureType},
};

fn io_error(error: io::Error) -> StatusCode {
    if matches!(
        error.kind(),
        ErrorKind::AlreadyExists | ErrorKind::NotFound | ErrorKind::NotADirectory
    ) {
        return CONFLICT;
    }
    crate::logging::log!("Library file edit: {error}");
    INTERNAL
}

fn directory(path: &Path, create: bool) -> Result<(), StatusCode> {
    if create
        && let Err(e) = fs::create_dir(path)
        && e.kind() != ErrorKind::AlreadyExists
    {
        return Err(io_error(e));
    }
    if !path.symlink_metadata().map_err(io_error)?.is_dir() {
        return Err(CONFLICT);
    }
    Ok(())
}

fn file(root: &Path, path: &str, create: bool) -> Result<std::path::PathBuf, StatusCode> {
    let parts: Vec<_> = Path::new(path).components().collect();
    let [
        Component::Normal(artist),
        Component::Normal(album),
        Component::Normal(name),
    ] = parts.as_slice()
    else {
        return Err(INVALID);
    };
    if *artist == STAGING_DIR {
        return Err(INVALID);
    }
    let artist = root.join(artist);
    directory(&artist, create)?;
    let dir = artist.join(album);
    directory(&dir, create)?;
    let path = dir.join(name);
    match path.symlink_metadata() {
        Ok(meta) if meta.is_file() => Ok(path),
        Err(error) if create && error.kind() == ErrorKind::NotFound => Ok(path),
        _ => Err(CONFLICT),
    }
}

fn sync(path: &Path) -> Result<(), StatusCode> {
    File::open(path)
        .and_then(|f| f.sync_all())
        .map_err(io_error)
}

pub(super) fn prepare(root: &Path, stage: &Path, edit: &Edit) -> Result<(), StatusCode> {
    directory(&root.join(STAGING_DIR), true)?;
    fs::create_dir(stage).map_err(io_error)?;
    for old in &edit.old_paths {
        file(root, old, false)?;
    }
    for new in &edit.new_paths {
        let target = file(root, new, true)?;
        if target.try_exists().map_err(io_error)? && !edit.old_paths.contains(new) {
            return Err(CONFLICT);
        }
    }
    let picture = if let Some(path) = &edit.cover {
        let mime = cover_mime(Path::new(path)).ok_or(INVALID)?;
        let data = if let Some(image) = &edit.image {
            image.clone()
        } else {
            let old = file(
                root,
                relative(edit.old_cover.as_deref().ok_or(INVALID)?),
                false,
            )?;
            check_cover(&old, mime).map_err(|_| INVALID)?;
            fs::read(old).map_err(io_error)?
        };
        if edit.new_paths.last().is_some_and(|p| p == path) {
            let dest = stage.join(format!("new-{}", edit.new_paths.len() - 1));
            fs::write(&dest, &data).map_err(io_error)?;
            check_cover(&dest, mime).map_err(|_| INVALID)?;
            sync(&dest)?;
        }
        Some(Picture {
            mime_type: mime.into(),
            picture_type: PictureType::CoverFront,
            description: String::new(),
            data,
        })
    } else {
        None
    };
    for (index, track) in edit.tracks.iter().filter(|t| t.changed).enumerate() {
        let source = file(root, &track.source, false)?;
        check_mp3(&source).map_err(|_| INVALID)?;
        let dest = stage.join(format!("new-{index}"));
        let mut output = File::create_new(&dest).map_err(io_error)?;
        io::copy(&mut File::open(&source).map_err(io_error)?, &mut output).map_err(io_error)?;
        drop(output);
        let mut tag = id3::no_tag_ok(Tag::read_from_path(&dest))
            .map_err(|_| INVALID)?
            .unwrap_or_default();
        tag.set_title(&track.title);
        if track.track_artists.is_empty() {
            tag.set_artist(&edit.credit);
        } else {
            tag.set_artist(track.track_artists.join(", "));
        }
        tag.set_album_artist(&edit.credit);
        tag.set_album(&edit.title);
        tag.remove("TDRC");
        tag.set_year(edit.year.into());
        tag.remove("TPOS");
        tag.remove("TRCK");
        tag.set_track(track.number as u32);
        if let Some(image) = &picture {
            // FFmpeg labels the downloader's untyped album artwork as Other.
            tag.remove_picture_by_type(PictureType::Other);
            tag.remove_picture_by_type(PictureType::CoverFront);
            tag.add_frame(image.clone());
        }
        tag.write_to_path(&dest, Version::Id3v23)
            .map_err(|_| INTERNAL)?;
        check_mp3(&dest).map_err(|_| INVALID)?;
        sync(&dest)?;
    }
    sync(stage)?;
    sync(&root.join(STAGING_DIR))
}

pub(super) fn install(root: &Path, stage: &Path, edit: &Edit) -> Result<(), StatusCode> {
    for (i, path) in edit.old_paths.iter().enumerate() {
        let src = file(root, path, false)?;
        fs::rename(src, stage.join(format!("old-{i}"))).map_err(io_error)?;
    }
    sync(stage)?;
    for (i, path) in edit.new_paths.iter().enumerate() {
        fs::hard_link(stage.join(format!("new-{i}")), file(root, path, true)?).map_err(io_error)?;
    }
    let mut dirs = std::collections::HashSet::new();
    for path in edit.new_paths.iter().chain(&edit.old_paths) {
        let dir = root.join(path).parent().ok_or(INVALID)?.to_owned();
        if dirs.insert(dir.clone()) {
            sync(&dir)?;
            sync(dir.parent().ok_or(INVALID)?)?;
        }
    }
    sync(root)
}

// Only unlink files installed by this edit. A conflicting user file must survive rollback.
fn undo(root: &Path, stage: &Path, old: &[String], new: &[String]) -> Result<(), StatusCode> {
    if !stage.try_exists().map_err(io_error)? {
        return Ok(());
    }
    directory(&root.join(STAGING_DIR), false)?;
    directory(stage, false)?;
    for (i, path) in new.iter().enumerate() {
        let prepared = stage.join(format!("new-{i}"));
        if !prepared.try_exists().map_err(io_error)? {
            continue;
        }
        let staged = prepared.symlink_metadata().map_err(io_error)?;
        let dest = file(root, path, true)?;
        if let Ok(actual) = dest.symlink_metadata()
            && (actual.dev(), actual.ino()) == (staged.dev(), staged.ino())
        {
            fs::remove_file(dest).map_err(io_error)?;
        }
    }
    for (i, path) in old.iter().enumerate() {
        let backup = stage.join(format!("old-{i}"));
        if !backup.try_exists().map_err(io_error)? {
            continue;
        }
        let dest = file(root, path, true)?;
        if dest.try_exists().map_err(io_error)? {
            return Err(CONFLICT);
        }
        fs::rename(backup, &dest).map_err(io_error)?;
        sync(dest.parent().ok_or(INVALID)?)?;
    }
    Ok(())
}

pub(crate) async fn recover(pool: &PgPool, root: &Path) -> Result<(), StatusCode> {
    let row: Option<(String, Vec<String>, Vec<String>)> = sqlx::query_as(
        "SELECT stage, originals, replacements FROM pending_library_edit FOR UPDATE",
    )
    .fetch_optional(pool)
    .await
    .map_err(db)?;
    if let Some((stage, old, new)) = row {
        if !stage.starts_with("edit-") || stage.contains('/') {
            return Err(INTERNAL);
        }
        let folder = root.join(STAGING_DIR).join(&stage);
        let base = root.to_owned();
        tokio::task::spawn_blocking(move || undo(&base, &folder, &old, &new))
            .await
            .map_err(|_| INTERNAL)??;
        sqlx::query("DELETE FROM pending_library_edit WHERE stage=$1")
            .bind(&stage)
            .execute(pool)
            .await
            .map_err(db)?;
        cleanup(root, &stage).await;
    }
    Ok(())
}

pub(super) fn remove_empty_dirs(root: &Path, paths: &[String]) {
    for path in paths {
        let Some(dir) = Path::new(path).parent() else {
            continue;
        };
        if fs::remove_dir(root.join(dir)).is_ok()
            && let Some(artist) = dir.parent()
        {
            let _ = fs::remove_dir(root.join(artist));
        }
    }
}

pub(super) async fn cleanup(root: &Path, stage: &str) {
    if let Err(e) = tokio::fs::remove_dir_all(root.join(STAGING_DIR).join(stage)).await
        && e.kind() != ErrorKind::NotFound
    {
        crate::logging::log!("Cannot clear library edit staging: {e}");
    }
}

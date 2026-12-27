use super::*;

pub(super) struct StagedFiles<'a> {
    root: &'a FilePath,
    stage: &'a FilePath,
    destination: PathBuf,
    artist: PathBuf,
    filename: String,
    existing: bool,
}

pub(super) async fn stage<'a>(
    root: &'a FilePath,
    stage: &'a FilePath,
    prepared: &FilePath,
    single: &Single,
) -> Result<StagedFiles<'a>, StatusCode> {
    let destination = root.join(single.directory());
    let artist = root.join(&single.artist);
    match fs::symlink_metadata(&artist).await {
        Ok(metadata) if metadata.is_dir() => {}
        Err(error) if error.kind() == io::ErrorKind::NotFound => {
            fs::create_dir(&artist).await.map_err(internal)?;
        }
        Ok(_) => return Err(StatusCode::CONFLICT),
        Err(error) => return Err(internal(error)),
    }
    let filename = single.filename();
    fs::hard_link(prepared.join(&filename), stage.join(&filename))
        .await
        .map_err(internal)?;
    let cover = prepared.join("cover.jpg");
    if fs::try_exists(&cover).await.map_err(internal)? {
        fs::hard_link(cover, stage.join("cover.jpg"))
            .await
            .map_err(internal)?;
    }
    let existing = match fs::symlink_metadata(&destination).await {
        Ok(meta) if meta.is_dir() => {
            if fs::try_exists(destination.join(&filename))
                .await
                .map_err(internal)?
            {
                return Err(StatusCode::CONFLICT);
            }
            true
        }
        Ok(_) => return Err(StatusCode::CONFLICT),
        Err(e) if e.kind() == io::ErrorKind::NotFound => false,
        Err(e) => return Err(internal(e)),
    };
    Ok(StagedFiles {
        root,
        stage,
        destination,
        artist,
        filename,
        existing,
    })
}

impl StagedFiles<'_> {
    pub(super) async fn install(self) -> Result<(), StatusCode> {
        let Self {
            root,
            stage,
            destination,
            artist,
            filename,
            existing,
        } = self;
        if existing {
            if fs::try_exists(stage.join("cover.jpg"))
                .await
                .map_err(internal)?
            {
                match fs::hard_link(stage.join("cover.jpg"), destination.join("cover.jpg")).await {
                    Err(e) if e.kind() == io::ErrorKind::AlreadyExists => (),
                    result => result.map_err(internal)?,
                }
            }
            fs::hard_link(stage.join(&filename), destination.join(&filename))
                .await
                .map_err(|e| {
                    if e.kind() == io::ErrorKind::AlreadyExists {
                        StatusCode::CONFLICT
                    } else {
                        internal(e)
                    }
                })?;
        } else {
            fs::rename(stage, &destination).await.map_err(internal)?;
        }
        for directory in [destination.as_path(), artist.as_path(), root] {
            File::open(directory)
                .await
                .map_err(internal)?
                .sync_all()
                .await
                .map_err(internal)?;
        }
        Ok(())
    }
}

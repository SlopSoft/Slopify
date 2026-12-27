use super::*;

pub(crate) async fn start(
    pool: PgPool,
    endpoint: Option<String>,
    root: Option<PathBuf>,
) -> Result<Option<Arc<Imports>>, Box<dyn std::error::Error>> {
    let (Some(endpoint), Some(root)) = (endpoint, root) else {
        return Ok(None);
    };
    let channel = Channel::from_shared(endpoint)?
        .connect_timeout(Duration::from_secs(3))
        .connect_lazy();
    let stage = root.join(STAGING_DIR);
    reset_staging(&stage).await?;
    fs::create_dir_all(stage.join("prepared")).await?;
    let (artist_updates, updates) = mpsc::channel(64);
    let imports = Arc::new(Imports::new(channel, root, artist_updates));
    tokio::spawn(artists::run(
        pool.clone(),
        imports.downloader.clone(),
        updates,
    ));
    tokio::spawn(rotation::run(pool, imports.downloader.clone()));
    Ok(Some(imports))
}

impl Imports {
    pub(super) fn new(channel: Channel, root: PathBuf, artist_updates: mpsc::Sender<i64>) -> Self {
        Self {
            artist_updates,
            downloader: DownloaderClient::new(channel).max_decoding_message_size(128 * 1024),
            root,
            searches: Semaphore::new(2),
            connections: Semaphore::new(2),
            downloads: DownloadSlots::new(),
            previews: Semaphore::new(1),
            thumbnails: Semaphore::new(1),
            lyrics: Semaphore::new(2),
            prepared: Mutex::new(VecDeque::new()),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn disabled_downloader_leaves_staging_intact() {
        let pool = sqlx::postgres::PgPoolOptions::new()
            .connect_lazy("postgres://localhost")
            .unwrap();
        let root = std::env::temp_dir().join(format!("slopify-disabled-{}", std::process::id()));
        fs::create_dir(&root).await.unwrap();
        let stage = root.join(STAGING_DIR);
        fs::create_dir(&stage).await.unwrap();
        assert!(
            start(pool.clone(), None, Some(root.clone()))
                .await
                .unwrap()
                .is_none()
        );
        assert!(
            start(pool, Some("invalid".into()), None)
                .await
                .unwrap()
                .is_none()
        );
        assert!(stage.exists());
        fs::remove_dir_all(root).await.unwrap();
    }
}

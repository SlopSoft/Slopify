use super::*;

use tonic::codegen::tokio_stream::{Stream, StreamExt};

const MAX_AUDIO_BYTES: u64 = 52 * 1024 * 1024;
const PREPARED_TRACK_LIMIT: usize = 8;

pub(super) struct DownloadSlots {
    youtube_music: Semaphore,
    yandex: Semaphore,
}

impl DownloadSlots {
    pub(super) fn new() -> Self {
        Self {
            youtube_music: Semaphore::new(2),
            yandex: Semaphore::new(2),
        }
    }

    pub(super) fn for_track(&self, id: &str) -> &Semaphore {
        if yandex_ids(id).is_some() {
            &self.yandex
        } else {
            &self.youtube_music
        }
    }
}

pub(super) struct PreparedTrack {
    pub(super) directory: PathBuf,
    single: OnceCell<Single>,
}

impl PreparedTrack {
    pub(super) fn metadata(&self) -> Result<&Single, StatusCode> {
        self.single.get().ok_or(INTERNAL)
    }
}

pub(super) async fn preview(
    State(pool): State<PgPool>,
    Extension(imports): Extension<Arc<Imports>>,
    Path((provider, id)): Path<(String, String)>,
    headers: HeaderMap,
) -> Result<Response, StatusCode> {
    let (account_id, _) = music_session(&pool, &headers).await?;
    let id = Recording::new(&provider, &id)
        .ok_or(StatusCode::UNPROCESSABLE_ENTITY)?
        .import_key();
    let _permit = imports.previews.try_acquire().map_err(busy)?;
    let (file, metadata) = match existing_import(&pool, &imports, &id).await? {
        Some(single) => {
            let roots = MediaRoots {
                local: Some(imports.root.clone()),
                archive: None,
            };
            open(&roots, &single.audio_path()).await?
        }
        None => {
            let prepared = prepare_track(&pool, &imports, &id, account_id, None).await?;
            let single = prepared.metadata()?;
            let file = File::open(prepared.directory.join(single.filename()))
                .await
                .map_err(internal)?;
            let metadata = file.metadata().await.map_err(internal)?;
            (file, metadata)
        }
    };
    let size = metadata.len();
    Response::builder()
        .header(header::CONTENT_TYPE, "audio/mpeg")
        .header(header::CONTENT_LENGTH, size)
        .header(header::CACHE_CONTROL, "no-store")
        .header(header::X_CONTENT_TYPE_OPTIONS, "nosniff")
        .body(Body::from_stream(ReaderStream::with_capacity(
            file.take(size),
            64 * 1024,
        )))
        .map_err(internal)
}

pub(super) async fn prepare_track(
    pool: &PgPool,
    imports: &Arc<Imports>,
    id: &str,
    account_id: i64,
    updates: Option<&Updates>,
) -> Result<Arc<PreparedTrack>, StatusCode> {
    let track = cache_entry(imports, id, account_id).await?;
    timeout(
        DOWNLOAD_TIMEOUT,
        track.single.get_or_try_init(|| async {
            let token = if yandex_ids(id).is_some() {
                credential(pool, imports, account_id).await?
            } else {
                None
            };
            let stream = grpc::download(&imports.downloader, id, account_id, token).await?;
            download_to_stage(stream, &track.directory, updates).await
        }),
    )
    .await
    .map_err(|_| StatusCode::GATEWAY_TIMEOUT)??;
    Ok(track)
}

async fn cache_entry(
    imports: &Arc<Imports>,
    id: &str,
    account_id: i64,
) -> Result<Arc<PreparedTrack>, StatusCode> {
    // Finish eviction and update the map even if the initiating client disconnects.
    let cache = imports.clone();
    let key = format!("{account_id}-{id}");
    tokio::spawn(async move {
        let mut entries = cache.prepared.lock().await;
        let track = if let Some(index) = entries.iter().position(|(stored, _)| stored == &key) {
            entries.remove(index).ok_or(INTERNAL)?.1
        } else {
            if entries.len() >= PREPARED_TRACK_LIMIT {
                let index = entries
                    .iter()
                    .position(|(_, track)| Arc::strong_count(track) == 1)
                    .ok_or(StatusCode::TOO_MANY_REQUESTS)?;
                reset_staging(&entries[index].1.directory)
                    .await
                    .map_err(internal)?;
                entries.remove(index);
            }
            Arc::new(PreparedTrack {
                directory: cache.root.join(STAGING_DIR).join("prepared").join(&key),
                single: OnceCell::new(),
            })
        };
        entries.push_back((key, track.clone()));
        Ok::<_, StatusCode>(track)
    })
    .await
    .map_err(internal)?
}

async fn download_to_stage(
    mut stream: impl Stream<Item = Result<DownloadPart, tonic::Status>> + Unpin,
    stage: &FilePath,
    updates: Option<&Updates>,
) -> Result<Single, StatusCode> {
    reset_staging(stage).await.map_err(internal)?;
    fs::create_dir(stage).await.map_err(internal)?;
    let result = receive(&mut stream, stage, updates).await;
    if result.is_err()
        && let Err(error) = reset_staging(stage).await
    {
        internal(error);
    }
    result
}

async fn receive(
    stream: &mut (impl Stream<Item = Result<DownloadPart, tonic::Status>> + Unpin),
    stage: &FilePath,
    updates: Option<&Updates>,
) -> Result<Single, StatusCode> {
    let meta = loop {
        match stream
            .next()
            .await
            .transpose()
            .map_err(upstream)?
            .and_then(|part| part.part)
        {
            Some(Part::Metadata(meta)) => break meta,
            Some(Part::Progress(progress)) => {
                if let Some(tx) = updates {
                    // A slow client must not delay the download or publication.
                    let _ = tx.try_send(Ok(event([
                        ("received", progress.received.into()),
                        ("total", progress.total.into()),
                        ("processing", progress.processing.into()),
                    ])));
                }
            }
            _ => return Err(BAD_GATEWAY),
        }
    };
    let single = Single::from_metadata(meta)?;
    let cover_path = stage.join("cover.jpg");
    let audio_path = stage.join(single.filename());
    let mut cover = None;
    let mut audio = File::create_new(&audio_path).await.map_err(internal)?;
    let mut cover_bytes = 0;
    let mut audio_bytes = 0;
    while let Some(part) = stream.next().await.transpose().map_err(upstream)? {
        let (chunk, file, size, limit) = match part.part {
            Some(Part::Cover(bytes)) if !bytes.is_empty() => {
                if cover.is_none() {
                    cover = Some(File::create_new(&cover_path).await.map_err(internal)?);
                }
                (
                    bytes,
                    cover.as_mut().ok_or(INTERNAL)?,
                    &mut cover_bytes,
                    MAX_COVER_BYTES,
                )
            }
            Some(Part::Audio(bytes)) => (bytes, &mut audio, &mut audio_bytes, MAX_AUDIO_BYTES),
            _ => return Err(BAD_GATEWAY),
        };
        *size += chunk.len() as u64;
        if *size > limit {
            return Err(BAD_GATEWAY);
        }
        file.write_all(&chunk).await.map_err(internal)?;
    }
    if let Some(cover) = cover {
        cover.sync_all().await.map_err(internal)?;
    }
    audio.sync_all().await.map_err(internal)?;
    tokio::task::spawn_blocking(move || {
        check_mp3(&audio_path)?;
        if cover_bytes > 0 {
            check_cover(&cover_path, "image/jpeg")?;
        }
        Ok::<_, io::Error>(())
    })
    .await
    .map_err(internal)?
    .map_err(|error| {
        crate::logging::log!("Invalid media from YouTube Music downloader: {error}");
        BAD_GATEWAY
    })?;
    Ok(single)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn download_slots_are_independent_per_service() {
        let slots = DownloadSlots::new();
        let youtube_music = slots.for_track("abcdefghijk");
        let yandex = slots.for_track("yandex:12-34");
        let _first = youtube_music.try_acquire().unwrap();
        let second = youtube_music.try_acquire().unwrap();
        let _third = yandex.try_acquire().unwrap();
        let _fourth = yandex.try_acquire().unwrap();
        assert!(slots.for_track("12345678901").try_acquire().is_err());
        assert!(slots.for_track("yandex:13-34").try_acquire().is_err());
        drop(second);
        assert!(youtube_music.try_acquire().is_ok());
        assert!(yandex.try_acquire().is_err());
    }

    #[tokio::test]
    async fn cache_shares_only_within_account_and_never_evicts_active_tracks() {
        let root = std::env::temp_dir().join(format!("slopify-prepared-{}", std::process::id()));
        fs::create_dir(&root).await.unwrap();
        fs::create_dir_all(root.join(STAGING_DIR).join("prepared"))
            .await
            .unwrap();
        let channel = Channel::from_static("http://127.0.0.1:1").connect_lazy();
        let imports = Arc::new(Imports::new(channel, root.clone(), mpsc::channel(1).0));
        let id = "abcdefghijk";
        let (first, second) =
            tokio::join!(cache_entry(&imports, id, 1), cache_entry(&imports, id, 1));
        let first = first.unwrap();
        assert!(Arc::ptr_eq(&first, &second.unwrap()));
        let mut active = Vec::new();
        for account in 2..=PREPARED_TRACK_LIMIT {
            let other = cache_entry(&imports, id, account as i64).await.unwrap();
            assert_ne!(other.directory, first.directory);
            active.push(other);
        }
        assert!(matches!(
            cache_entry(&imports, id, 99).await,
            Err(StatusCode::TOO_MANY_REQUESTS)
        ));
        let unused = active.remove(0).directory.clone();
        fs::create_dir(&unused).await.unwrap();
        cache_entry(&imports, id, 99).await.unwrap();
        assert!(!unused.exists());
        assert!(Arc::ptr_eq(
            &first,
            &cache_entry(&imports, id, 1).await.unwrap()
        ));
        fs::remove_dir_all(root).await.unwrap();
    }

    #[tokio::test]
    async fn truncated_download_is_discarded_before_retry() {
        use tonic::codegen::tokio_stream::iter;
        let root = std::env::temp_dir().join(format!("slopify-stream-{}", std::process::id()));
        fs::create_dir(&root).await.unwrap();
        let stage = root.join("partial");
        let metadata = DownloadPart {
            part: Some(Part::Metadata(TrackMetadata {
                artist: "Artist".into(),
                title: "Song".into(),
                album: "Album".into(),
                number: 1,
                year: 2026,
                ..Default::default()
            })),
        };
        let audio = DownloadPart {
            part: Some(Part::Audio(vec![0xff, 0xfb, 0x90, 0, 0, 0, 0, 0, 0, 0])),
        };
        let broken = DownloadPart {
            part: Some(Part::Audio(b"ID3".to_vec())),
        };
        for parts in [
            vec![],
            vec![Ok(metadata.clone())],
            vec![Ok(metadata.clone()), Ok(broken)],
            vec![
                Ok(metadata.clone()),
                Ok(audio.clone()),
                Err(tonic::Status::unavailable("interrupted")),
            ],
        ] {
            let result = download_to_stage(iter(parts), &stage, None).await;
            assert!(matches!(result, Err(BAD_GATEWAY)));
            assert!(!stage.exists());
        }
        let single = download_to_stage(iter([Ok(metadata), Ok(audio)]), &stage, None)
            .await
            .unwrap();
        assert_eq!(
            fs::metadata(stage.join(single.filename()))
                .await
                .unwrap()
                .len(),
            10
        );
        fs::remove_dir_all(root).await.unwrap();
    }
}

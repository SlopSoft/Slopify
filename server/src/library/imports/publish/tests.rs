use super::*;

use super::catalog::link_source;

#[sqlx::test]
#[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
async fn publish_album(pool: PgPool) {
    let root = std::env::temp_dir().join(format!("slopify-album-{}", std::process::id()));
    fs::create_dir(&root).await.unwrap();
    for number in [2, 103, 104] {
        let single = Single {
            artist: "A, B, C".into(),
            artists: vec!["A, B".into(), "C".into()],
            track_artists: if number == 103 {
                vec!["A, B".into(), "C".into(), "Guest".into()]
            } else {
                vec![]
            },
            title: format!("Track {number}"),
            album: "Release".into(),
            release_year: 2025,
            track_number: number,
            yandex_id: Some(number.to_string()),
            yandex_audio: number != 103,
        };
        let id = if number == 104 {
            "yandex:104-25".to_owned()
        } else {
            format!("{number:011}")
        };
        let stage = root.join(&id);
        fs::create_dir(&stage).await.unwrap();
        fs::write(root.join(single.filename()), id.as_bytes())
            .await
            .unwrap();
        let album = publish_track(&pool, &root, &id, &stage, &root, &single)
            .await
            .unwrap();
        assert_eq!(album.1["title"], "Release");
        assert_eq!(album.1["artists"][0], "A, B");
        assert_eq!(album.1["artists"][1], "C");
        let provider: String = sqlx::query_scalar(
            "SELECT provider FROM track_sources JOIN tracks ON tracks.id = track_id
             WHERE is_audio AND track_number = $1",
        )
        .bind(number)
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(
            provider,
            if number != 103 {
                "yandex_music"
            } else {
                "youtube_music"
            }
        );
        assert_eq!(
            linked_album(&pool, "yandex_music", &number.to_string())
                .await
                .unwrap(),
            Some(album)
        );
    }
    let dir = root.join("A, B, C/[2025] Release");
    assert_eq!(
        fs::read(dir.join("[02] Track 2.mp3")).await.unwrap(),
        b"00000000002"
    );
    assert!(dir.join("[103] Track 103.mp3").exists());
    let before: Vec<(i64, JsonValue)> =
        sqlx::query_as("SELECT id, song FROM library_songs ORDER BY id")
            .fetch_all(&pool)
            .await
            .unwrap();
    assert_eq!(before[1].1["artists"][2], "Guest");
    assert_eq!(before[1].1["album"]["id"], before[0].1["album"]["id"]);
    assert_eq!(before[1].1["album"]["artists"].as_array().unwrap().len(), 2);
    sqlx::query("DELETE FROM album_artists")
        .execute(&pool)
        .await
        .unwrap();
    sqlx::query("DELETE FROM track_sources")
        .execute(&pool)
        .await
        .unwrap();
    let recovered: i64 = sqlx::query_scalar("SELECT count(*) FROM unlinked_media_imports")
        .fetch_one(&pool)
        .await
        .unwrap();
    assert_eq!(recovered, 3);
    crate::library::scan::import_at_startup(
        &pool,
        MediaRoots {
            local: Some(root.clone()),
            archive: None,
        },
    )
    .await
    .unwrap();
    let after: Vec<(i64, JsonValue)> =
        sqlx::query_as("SELECT id, song FROM library_songs ORDER BY id")
            .fetch_all(&pool)
            .await
            .unwrap();
    assert_eq!(before, after);
    let providers: Vec<String> = sqlx::query_scalar(
        "SELECT provider FROM track_sources JOIN tracks ON tracks.id = track_id
         WHERE is_audio ORDER BY track_number",
    )
    .fetch_all(&pool)
    .await
    .unwrap();
    assert_eq!(providers, ["yandex_music", "youtube_music", "yandex_music"]);
    let links: i64 = sqlx::query_scalar("SELECT count(*) FROM track_sources JOIN tracks ON tracks.id=track_id WHERE track_number=104")
        .fetch_one(&pool).await.unwrap();
    assert_eq!(links, 1);
    // The same directory can contain manual files and new downloads.
    // Old downloads may still be available only in the read-only volume.
    let music = root.join("music");
    let release = music.join("A, B, C/[2025] Release");
    fs::create_dir_all(&release).await.unwrap();
    let mp3 = [0xff, 0xfb, 0x90, 0, 0, 0, 0, 0, 0, 0];
    fs::write(release.join("[02] Track 2.mp3"), mp3)
        .await
        .unwrap();
    fs::write(release.join("[03] Manual.mp3"), mp3)
        .await
        .unwrap();
    let roots = MediaRoots {
        local: Some(music),
        archive: Some(root.clone()),
    };
    crate::library::scan::import_at_startup(&pool, roots.clone())
        .await
        .unwrap();
    let paths: Vec<String> =
        sqlx::query_scalar("SELECT audio_path FROM tracks ORDER BY track_number")
            .fetch_all(&pool)
            .await
            .unwrap();
    assert_eq!(paths.len(), 4);
    assert_eq!(
        paths[0],
        "/downloads/A, B, C/[2025] Release/[02] Track 2.mp3"
    );
    assert_eq!(paths[1], "A, B, C/[2025] Release/[03] Manual.mp3");
    assert_eq!(open(&roots, &paths[0]).await.unwrap().1.len(), 10);
    assert_eq!(open(&roots, &paths[2]).await.unwrap().1.len(), 11);
    fs::remove_dir_all(root).await.unwrap();
}

#[sqlx::test]
#[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
async fn switch_sources(pool: PgPool) {
    let single = Single {
        artist: "Artist".into(),
        artists: vec![],
        track_artists: vec![],
        title: "Single".into(),
        release_year: 2026,
        album: "Album".into(),
        track_number: 1,
        yandex_id: None,
        yandex_audio: false,
    };
    let id = "abcdefghijk";
    let album = index_single(&pool, FilePath::new(""), id, &single)
        .await
        .unwrap();
    let track: i64 = sqlx::query_scalar("SELECT id FROM tracks")
        .fetch_one(&pool)
        .await
        .unwrap();
    sqlx::raw_sql(
        "INSERT INTO accounts(username,password_hash) VALUES ('alice','x');
         INSERT INTO playlists(owner_id,name) VALUES (1,'Mix');
         INSERT INTO playlist_tracks(playlist_id,track_id) SELECT 1,id FROM tracks;
             INSERT INTO track_ratings(account_id,track_id,liked) SELECT 1,id,true FROM tracks;",
    )
    .execute(&pool)
    .await
    .unwrap();

    let mut tx = pool.begin().await.unwrap();
    link_source(&mut tx, track, "yandex_music", id, false, true)
        .await
        .unwrap();
    link_source(&mut tx, track, "youtube_music", "other", true, false)
        .await
        .unwrap();
    sqlx::query("UPDATE tracks SET title = 'Updated', audio_path = 'new.mp3' WHERE id = $1")
        .bind(track)
        .execute(&mut *tx)
        .await
        .unwrap();
    tx.commit().await.unwrap();

    for (provider, key) in [
        ("youtube_music", id),
        ("yandex_music", id),
        ("youtube_music", "other"),
    ] {
        assert_eq!(
            linked_album(&pool, provider, key).await.unwrap().as_ref(),
            Some(&album)
        );
    }
    let row: (i64, String, String, String, String) = sqlx::query_as(
        "SELECT p.track_id, t.title, t.audio_path, a.provider, m.provider
         FROM playlist_tracks p JOIN tracks t ON t.id = p.track_id
         JOIN track_sources a ON a.track_id = t.id AND a.is_audio
         JOIN track_sources m ON m.track_id = t.id AND m.is_metadata",
    )
    .fetch_one(&pool)
    .await
    .unwrap();
    assert_eq!(
        row,
        (
            track,
            "Updated".into(),
            "new.mp3".into(),
            "youtube_music".into(),
            "yandex_music".into()
        )
    );

    assert_eq!(
        sqlx::query_scalar::<_, i64>(
            "SELECT track_id FROM track_ratings WHERE account_id=1 AND liked"
        )
        .fetch_one(&pool)
        .await
        .unwrap(),
        track
    );

    let other = Single {
        title: "Other".into(),
        album: "Other".into(),
        ..single
    };
    assert_eq!(
        index_single(&pool, FilePath::new(""), id, &other).await,
        Err(StatusCode::CONFLICT)
    );
    assert_eq!(
        sqlx::query_scalar::<_, i64>("SELECT count(*) FROM tracks")
            .fetch_one(&pool)
            .await
            .unwrap(),
        1
    );
}
#[sqlx::test]
#[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
async fn recovers_reservation_and_installed_file(pool: PgPool) {
    let root = std::env::temp_dir().join(format!("slopify-resume-{}", std::process::id()));
    fs::create_dir(&root).await.unwrap();
    let roots = MediaRoots {
        local: Some(root.clone()),
        archive: None,
    };
    let stage = root.join(STAGING_DIR).join("attempt");
    let prepared = root.join(STAGING_DIR).join("prepared");
    fs::create_dir_all(&stage).await.unwrap();
    fs::create_dir(&prepared).await.unwrap();
    let id = "abcdefghijk";
    let single = Single::from_metadata(TrackMetadata {
        artist: "Artist".into(),
        title: "Song".into(),
        album: "Release".into(),
        year: 2026,
        number: 1,
        yandex_id: "12".into(),
        ..Default::default()
    })
    .unwrap();
    let bytes = [0xff, 0xfb, 0x90, 0, 0, 0, 0, 0, 0, 0];
    fs::write(prepared.join(single.filename()), bytes)
        .await
        .unwrap();

    // Crash after reservation. No staged file may appear in the catalog.
    files::stage(&root, &stage, &prepared, &single)
        .await
        .unwrap();
    catalog::reserve(&pool, id, &single).await.unwrap();
    crate::library::import_at_startup(&pool, roots.clone())
        .await
        .unwrap();
    assert_eq!(
        sqlx::query_scalar::<_, i64>("SELECT count(*) FROM tracks")
            .fetch_one(&pool)
            .await
            .unwrap(),
        0
    );
    reset_staging(&stage).await.unwrap();

    // The next attempt installs the file, but stops before SQL indexing.
    fs::create_dir(&stage).await.unwrap();
    let files = files::stage(&root, &stage, &prepared, &single)
        .await
        .unwrap();
    catalog::reserve(&pool, id, &single).await.unwrap();
    files.install().await.unwrap();
    crate::library::import_at_startup(&pool, roots.clone())
        .await
        .unwrap();
    let recovered = linked_album(&pool, YOUTUBE, id).await.unwrap().unwrap();
    assert_eq!(
        Some(recovered.clone()),
        linked_album(&pool, YANDEX, "12").await.unwrap()
    );
    crate::library::import_at_startup(&pool, roots)
        .await
        .unwrap();
    assert_eq!(
        Some(recovered),
        linked_album(&pool, YOUTUBE, id).await.unwrap()
    );
    assert_eq!(
        sqlx::query_scalar::<_, i64>("SELECT count(*) FROM tracks")
            .fetch_one(&pool)
            .await
            .unwrap(),
        1
    );
    assert_eq!(
        fs::read(root.join(single.directory()).join(single.filename()))
            .await
            .unwrap(),
        bytes
    );
    fs::remove_dir_all(root).await.unwrap();
}

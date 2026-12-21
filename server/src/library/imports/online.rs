use std::collections::HashSet;

use super::*;

pub(super) fn youtube_collection(kind: &str, id: &str) -> bool {
    let valid = match kind {
        "artist" => id.starts_with("UC") && id.len() == 24,
        "album" => {
            (id.starts_with("MPRE") && (5..=64).contains(&id.len()))
                || (id.starts_with("VLPL") && id.len() == 36)
        }
        _ => false,
    };
    valid && youtube_id_chars(id)
}

pub(super) async fn search(
    State(pool): State<PgPool>,
    Extension(imports): Extension<Arc<Imports>>,
    headers: HeaderMap,
    Json(fields): Json<HashMap<String, String>>,
) -> Result<impl IntoResponse, StatusCode> {
    let (account, _) = music_session(&pool, &headers).await?;
    let mut request = search_request(&fields, account)?;
    let kind = fields.get("kind").map_or("all", String::as_str);
    let query = &request.get_ref().query;
    let youtube_only = youtube_collection(kind, query);
    let yandex_only = matches!(kind, "artist" | "album") && catalog_id(query);
    if kind != "all" && !youtube_only && !yandex_only {
        return Err(StatusCode::UNPROCESSABLE_ENTITY);
    }
    request.get_mut().kind = kind.to_owned();
    let _permit = imports.searches.try_acquire().map_err(busy)?;
    let yandex = async {
        if youtube_only {
            return Ok(vec![]);
        }
        request.get_mut().credential = credential(&pool, &imports, account).await?;
        imports
            .downloader
            .clone()
            .search_yandex(request)
            .await
            .map(|r| r.into_inner().tracks)
            .map_err(upstream)
    };
    let youtube_music = async {
        if yandex_only {
            return Ok(proto::SearchResponse::default());
        }
        let mut youtube = search_request(&fields, account)?;
        youtube.get_mut().kind = kind.to_owned();
        imports
            .downloader
            .clone()
            .search(youtube)
            .await
            .map(tonic::Response::into_inner)
            .map_err(upstream)
    };
    let (music, videos) = tokio::join!(
        timeout(SEARCH_TIMEOUT, yandex),
        timeout(SEARCH_TIMEOUT, youtube_music)
    );
    let music = music.unwrap_or(Err(StatusCode::GATEWAY_TIMEOUT));
    let videos = videos.unwrap_or(Err(StatusCode::GATEWAY_TIMEOUT));
    if let Err(status) = &music
        && (kind != "all" || videos.is_err())
    {
        return Err(*status);
    }
    if let Err(status) = &videos
        && youtube_only
    {
        return Err(*status);
    }
    let missing = if music.is_err() {
        "Яндекс Музыка"
    } else if videos.is_err() {
        "YouTube Music"
    } else {
        ""
    };
    let youtube = videos.unwrap_or_default();
    let mut results = merge(music.unwrap_or_default(), youtube.results);
    if kind == "all" {
        let playlists = fields.get("artist_playlists").is_some_and(|v| v == "true");
        append_collections(&mut results, youtube.collections, playlists);
    }
    Ok((
        [(header::CACHE_CONTROL, "no-store")],
        Json(HashMap::from([
            ("results", JsonValue::Array(results)),
            ("unavailable", missing.into()),
        ])),
    ))
}

fn append_collections(
    results: &mut Vec<JsonValue>,
    collections: Vec<proto::MusicCollection>,
    playlists: bool,
) {
    let mut seen = HashSet::new();
    for item in collections {
        let key = item.browse_id;
        // Older clients reject the entire response on an unknown ID.
        if !playlists && key.starts_with("VLPL") {
            continue;
        }
        let kind = if key.starts_with("UC") {
            "artist"
        } else {
            "album"
        };
        if !youtube_collection(kind, &key) || item.title.is_empty() || !seen.insert(key.clone()) {
            continue;
        }
        results.push(JsonValue::Object(
            [
                ("id".into(), format!("{kind}/{key}").into()),
                ("title".into(), item.title.into()),
                ("artist".into(), item.artist.into()),
                ("source".into(), "YouTube Music".into()),
            ]
            .into_iter()
            .collect(),
        ));
    }
}

fn normalized(value: &str) -> String {
    value
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_lowercase()
}

fn same_recording(track: &proto::YandexTrack, video: &proto::SearchResult) -> bool {
    if track.kind != "track"
        || video.duration_ms == 0
        || track.duration_ms.abs_diff(video.duration_ms) > 2000
    {
        return false;
    }
    let artist = normalized(&track.artist);
    if normalized(video.artist.trim_end_matches(" - Topic")) != artist {
        return false;
    }
    let title = normalized(&video.title);
    let title = title.strip_suffix(" (official audio)").unwrap_or(&title);
    let expected = normalized(&track.title);
    title == expected
        || [" - ", " — ", " – "]
            .iter()
            .any(|sep| title == format!("{artist}{sep}{expected}"))
}

fn merge(music: Vec<proto::YandexTrack>, videos: Vec<proto::SearchResult>) -> Vec<JsonValue> {
    let mut seen = HashSet::new();
    let mut results = Vec::new();
    let mut tracks = Vec::new();
    for item in &music {
        if !catalog_id(&item.id) {
            continue;
        }
        let id = match item.kind.as_str() {
            "track" if catalog_id(&item.album_id) => {
                format!("yandex/{}-{}", item.id, item.album_id)
            }
            "artist" | "album" => format!("{}/{}", item.kind, item.id),
            _ => continue,
        };
        if !seen.insert(id.clone()) {
            continue;
        }
        if item.kind == "track" {
            tracks.push((results.len(), item));
        }
        results.push(JsonValue::Object(
            [
                ("id".into(), id.into()),
                ("title".into(), item.title.clone().into()),
                ("artist".into(), item.artist.clone().into()),
                ("album".into(), item.album.clone().into()),
                ("source".into(), "Яндекс Музыка".into()),
                ("cover_url".into(), item.cover_url.clone().into()),
            ]
            .into_iter()
            .collect(),
        ));
    }
    for video in videos {
        let id = format!("youtube_music/{}", video.video_id);
        if !video_id(&video.video_id) || !seen.insert(id.clone()) {
            continue;
        }
        let mut matches = tracks
            .iter()
            .filter(|(_, track)| same_recording(track, &video));
        if let Some((index, _)) = matches.next()
            && matches.next().is_none()
        {
            if results[*index].get("fallback").is_none() {
                results[*index]["fallback"] = id.into();
            }
            continue;
        }
        results.push(JsonValue::Object(
            [
                ("id".into(), id.into()),
                ("title".into(), video.title.into()),
                ("artist".into(), video.artist.into()),
                ("source".into(), "YouTube Music".into()),
            ]
            .into_iter()
            .collect(),
        ));
    }
    results
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keeps_versions_separate_and_merges_only_unique_matches() {
        let song = proto::YandexTrack {
            kind: "track".into(),
            id: "12".into(),
            album_id: "34".into(),
            title: "Song".into(),
            artist: "Artist".into(),
            duration_ms: 135000,
            ..Default::default()
        };
        let video = proto::SearchResult {
            video_id: "abcdefghijk".into(),
            title: "ARTIST - Song (Official Audio)".into(),
            artist: "Artist - Topic".into(),
            duration_ms: 136000,
        };
        let results = merge(vec![song.clone()], vec![video.clone()]);
        assert_eq!(results.len(), 1);
        assert_eq!(results[0]["id"], "yandex/12-34");
        assert_eq!(results[0]["fallback"], "youtube_music/abcdefghijk");
        let songs = merge(vec![], vec![video.clone(), video.clone()]);
        assert_eq!(songs.len(), 1);
        assert_eq!(songs[0]["source"], "YouTube Music");
        assert_eq!(songs[0]["id"], "youtube_music/abcdefghijk");
        for different in [
            proto::SearchResult {
                duration_ms: 138000,
                ..video.clone()
            },
            proto::SearchResult {
                artist: "Other".into(),
                ..video.clone()
            },
            proto::SearchResult {
                title: "Song (Live)".into(),
                ..video.clone()
            },
        ] {
            assert_eq!(merge(vec![song.clone()], vec![different]).len(), 2);
        }
        let other = proto::YandexTrack {
            album_id: "35".into(),
            ..song.clone()
        };
        assert_eq!(merge(vec![song, other], vec![video]).len(), 3);
    }

    #[test]
    fn keeps_distinct_youtube_collections_and_validates_their_routes() {
        let album = proto::MusicCollection {
            browse_id: "MPREb_nIXBtlD5Ypv".into(),
            title: "Плохие манеры".into(),
            artist: "Сметана band".into(),
        };
        let artist = proto::MusicCollection {
            browse_id: "UCQB9NNm7dgfuGWzBHI86mVw".into(),
            title: album.artist.clone(),
            ..Default::default()
        };
        assert!(!youtube_collection("artist", &album.browse_id));
        assert!(!youtube_collection("album", &artist.browse_id));
        assert!(!youtube_collection("album", "MPRE../a"));
        let mut results = Vec::new();
        let playlist = proto::MusicCollection {
            browse_id: "VLPL5S2j3s2lDU7x3owkkD3S6VJM2F-7FOM3".into(),
            ..album.clone()
        };
        assert!(!youtube_collection("artist", &playlist.browse_id));
        assert!(!youtube_collection("album", "VLPL123"));
        append_collections(
            &mut results,
            vec![album.clone(), artist, album, playlist.clone()],
            false,
        );
        assert_eq!(results.len(), 2);
        assert_eq!(results[0]["id"], "album/MPREb_nIXBtlD5Ypv");
        assert_eq!(results[1]["id"], "artist/UCQB9NNm7dgfuGWzBHI86mVw");
        append_collections(&mut results, vec![playlist], true);
        assert_eq!(
            results[2]["id"],
            "album/VLPL5S2j3s2lDU7x3owkkD3S6VJM2F-7FOM3"
        );
    }

    #[test]
    fn validates_external_ids_before_using_them_as_paths() {
        assert_eq!(import_key("yandex", "12-34").unwrap(), "yandex:12-34");
        assert!(import_key("yandex", "../34").is_err());
        assert!(import_key("youtube_music", "12-34").is_err());
        assert!(import_key("youtube", "abcdefghijk").is_err());
        assert_eq!(
            import_key("youtube_music", "abcdefghijk").unwrap(),
            "abcdefghijk"
        );
        assert!(import_key("unknown", "abcdefghijk").is_err());
    }
}

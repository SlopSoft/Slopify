use std::collections::HashSet;

use super::*;

mod matching;
use matching::Item;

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
    let playlists = fields.get("artist_playlists").is_some_and(|v| v == "true");
    let (results, missing) = combine(
        kind == "all",
        playlists,
        music.unwrap_or(Err(StatusCode::GATEWAY_TIMEOUT)),
        videos.unwrap_or(Err(StatusCode::GATEWAY_TIMEOUT)),
    )?;
    Ok((
        [(header::CACHE_CONTROL, "no-store")],
        Json(HashMap::from([
            ("results", JsonValue::Array(results)),
            ("unavailable", missing.into()),
        ])),
    ))
}

fn combine(
    all: bool,
    playlists: bool,
    music: Result<Vec<proto::YandexTrack>, StatusCode>,
    videos: Result<proto::SearchResponse, StatusCode>,
) -> Result<(Vec<JsonValue>, &'static str), StatusCode> {
    if let Err(status) = &music
        && (!all || videos.is_err())
    {
        return Err(*status);
    }
    if let Err(status) = &videos
        && !all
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
    if all {
        append_collections(&mut results, youtube.collections, playlists);
    }
    Ok((results, missing))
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

fn yandex_item(item: proto::YandexTrack) -> Option<Item> {
    if !catalog_id(&item.id) {
        return None;
    }
    let id = match item.kind.as_str() {
        "track" if catalog_id(&item.album_id) => format!("yandex/{}-{}", item.id, item.album_id),
        "artist" | "album" => format!("{}/{}", item.kind, item.id),
        _ => return None,
    };
    Some(Item {
        id,
        source: "Яндекс Музыка",
        title: item.title,
        artist: item.artist,
        album: Some(item.album),
        cover_url: Some(item.cover_url),
        duration_ms: (item.kind == "track").then_some(item.duration_ms),
        fallback: None,
    })
}

fn youtube_item(video: proto::SearchResult) -> Option<Item> {
    video_id(&video.video_id).then(|| Item {
        id: format!("youtube_music/{}", video.video_id),
        source: "YouTube Music",
        title: video.title,
        artist: video.artist,
        album: None,
        cover_url: None,
        duration_ms: Some(video.duration_ms),
        fallback: None,
    })
}

fn result_json(item: Item) -> JsonValue {
    let mut fields = JsonValue::Object(
        [
            ("id".into(), item.id.into()),
            ("title".into(), item.title.into()),
            ("artist".into(), item.artist.into()),
            ("source".into(), item.source.into()),
        ]
        .into_iter()
        .collect(),
    );
    for (name, value) in [
        ("album", item.album),
        ("cover_url", item.cover_url),
        ("fallback", item.fallback),
    ] {
        if let Some(value) = value {
            fields[name] = value.into();
        }
    }
    fields
}

fn merge(music: Vec<proto::YandexTrack>, videos: Vec<proto::SearchResult>) -> Vec<JsonValue> {
    matching::merge(
        music.into_iter().filter_map(yandex_item),
        videos.into_iter().filter_map(youtube_item),
    )
    .into_iter()
    .map(result_json)
    .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_global_search_can_fall_back_to_a_partial_result() {
        let videos = proto::SearchResponse {
            results: vec![proto::SearchResult {
                video_id: "abcdefghijk".into(),
                ..Default::default()
            }],
            ..Default::default()
        };
        let error = StatusCode::GATEWAY_TIMEOUT;
        let (items, missing) = combine(true, false, Err(error), Ok(videos)).unwrap();
        assert_eq!(missing, "Яндекс Музыка");
        assert_eq!(items[0]["id"], "youtube_music/abcdefghijk");
        assert!(items[0].get("album").is_none());
        let music = vec![proto::YandexTrack {
            kind: "album".into(),
            id: "2".into(),
            ..Default::default()
        }];
        let (items, missing) = combine(true, false, Ok(music), Err(error)).unwrap();
        assert_eq!(missing, "YouTube Music");
        assert_eq!(items[0]["id"], "album/2");
        assert_eq!(
            combine(true, false, Err(error), Err(BAD_GATEWAY)),
            Err(error)
        );
        assert_eq!(combine(false, false, Ok(vec![]), Err(error)), Err(error));
        assert_eq!(
            combine(false, false, Err(error), Ok(Default::default())),
            Err(error)
        );
    }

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
}

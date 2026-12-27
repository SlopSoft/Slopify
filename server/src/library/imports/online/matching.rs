use std::collections::HashSet;

pub(super) struct Item {
    pub id: String,
    pub source: &'static str,
    pub title: String,
    pub artist: String,
    pub album: Option<String>,
    pub cover_url: Option<String>,
    // Collections have no recording to match, even if a provider reports a duration.
    pub duration_ms: Option<u32>,
    pub fallback: Option<String>,
}

fn normalized(value: &str) -> String {
    value
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_lowercase()
}

fn same_recording(track: &Item, video: &Item) -> bool {
    let (Some(duration), Some(other)) = (track.duration_ms, video.duration_ms) else {
        return false;
    };
    if other == 0 || duration.abs_diff(other) > 2000 {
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

pub(super) fn merge(
    primary: impl Iterator<Item = Item>,
    secondary: impl Iterator<Item = Item>,
) -> Vec<Item> {
    let mut seen = HashSet::new();
    let mut results: Vec<_> = primary
        .filter(|item| seen.insert(item.id.clone()))
        .collect();
    let primary_count = results.len();
    for video in secondary {
        if !seen.insert(video.id.clone()) {
            continue;
        }
        let mut matches = results[..primary_count]
            .iter_mut()
            .filter(|track| same_recording(track, &video));
        if let Some(track) = matches.next()
            && matches.next().is_none()
        {
            track.fallback.get_or_insert(video.id);
        } else {
            results.push(video);
        }
    }
    results
}

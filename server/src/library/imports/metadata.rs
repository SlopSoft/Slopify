use super::*;

#[derive(sqlx::FromRow)]
pub(super) struct Single {
    pub(super) track_artists: Vec<String>,
    pub(super) artists: Vec<String>,
    pub(super) artist: String,
    pub(super) title: String,
    pub(super) release_year: i16,
    pub(super) album: String,
    pub(super) track_number: i16,
    pub(super) yandex_id: Option<String>,
    pub(super) yandex_audio: bool,
}

impl Single {
    pub(super) fn from_metadata(meta: TrackMetadata) -> Result<Self, StatusCode> {
        fn safe(name: &str) -> bool {
            !name.is_empty()
                && name.len() <= 120
                && name.trim_matches([' ', '.']) == name
                && !name.contains(['/', '\\'])
                && !name.chars().any(char::is_control)
        }
        if !safe(&meta.artist)
            || !meta
                .artists
                .iter()
                .chain(&meta.track_artists)
                .all(|name| safe(name))
            || !safe(&meta.title)
            || !safe(&meta.album)
            || !(1..=32767).contains(&meta.number)
            || (meta.yandex_audio && meta.yandex_id.is_empty())
            || meta.yandex_id.len() > 32
            || !meta.yandex_id.bytes().all(|c| c.is_ascii_digit())
            || meta.artist == STAGING_DIR
            || !(1..=9999).contains(&meta.year)
        {
            return Err(BAD_GATEWAY);
        }
        Ok(Self {
            track_artists: meta.track_artists,
            artists: meta.artists,
            artist: meta.artist,
            title: meta.title,
            release_year: meta.year as i16,
            album: meta.album,
            track_number: meta.number as i16,
            yandex_audio: meta.yandex_audio,
            yandex_id: (!meta.yandex_id.is_empty()).then_some(meta.yandex_id),
        })
    }

    pub(super) fn directory(&self) -> String {
        format!("{}/[{:04}] {}", self.artist, self.release_year, self.album)
    }

    pub(super) fn filename(&self) -> String {
        format!("[{:02}] {}.mp3", self.track_number, self.title)
    }

    pub(super) fn audio_path(&self) -> String {
        format!("{DOWNLOAD_PREFIX}{}/{}", self.directory(), self.filename())
    }

    pub(super) fn validate_source(&self, id: &str) -> Result<(), StatusCode> {
        if let Some((track, _)) = yandex_ids(id)
            && (!self.yandex_audio || self.yandex_id.as_deref() != Some(track))
        {
            return Err(BAD_GATEWAY);
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_invalid_paths_and_mismatched_direct_sources() {
        let valid = TrackMetadata {
            artist: "A".into(),
            title: "Song".into(),
            album: "Release".into(),
            year: 2026,
            number: 1,
            yandex_id: "12".into(),
            yandex_audio: true,
            ..Default::default()
        };
        for name in ["", "../A", STAGING_DIR, "A.", "A/B", "A\\B"] {
            assert!(
                Single::from_metadata(TrackMetadata {
                    artist: name.into(),
                    ..valid.clone()
                })
                .is_err()
            );
        }
        let single = Single::from_metadata(valid).unwrap();
        assert_eq!(single.validate_source("yandex:12-34"), Ok(()));
        assert_eq!(single.validate_source("yandex:13-34"), Err(BAD_GATEWAY));
    }
}

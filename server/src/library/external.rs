// External references are never Slopify track IDs.
pub(crate) enum Recording<'a> {
    Youtube(&'a str),
    Yandex(&'a str),
}

impl<'a> Recording<'a> {
    pub(super) fn new(provider: &str, id: &'a str) -> Option<Self> {
        match provider {
            "youtube_music" if video_id(id) => Some(Self::Youtube(id)),
            "yandex"
                if id
                    .split_once('-')
                    .is_some_and(|(t, a)| catalog_id(t) && catalog_id(a)) =>
            {
                Some(Self::Yandex(id))
            }
            _ => None,
        }
    }

    pub(crate) fn parse(path: &'a str) -> Option<Self> {
        let (provider, id) = path.split_once('/')?;
        Self::new(provider, id)
    }

    pub(super) fn import_key(self) -> String {
        match self {
            Self::Youtube(id) => id.to_owned(),
            Self::Yandex(id) => format!("yandex:{id}"),
        }
    }
}

pub(super) fn catalog_id(id: &str) -> bool {
    (1..=32).contains(&id.len()) && id.bytes().all(|c| c.is_ascii_digit())
}

pub(super) fn yandex_ids(key: &str) -> Option<(&str, &str)> {
    key.strip_prefix("yandex:")?.split_once('-')
}

pub(super) fn video_id(id: &str) -> bool {
    id.len() == 11 && youtube_id_chars(id)
}

pub(super) fn youtube_id_chars(id: &str) -> bool {
    id.bytes()
        .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_'))
}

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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_external_ids_before_using_them_as_paths() {
        assert_eq!(
            Recording::parse("yandex/12-34").unwrap().import_key(),
            "yandex:12-34"
        );
        assert_eq!(
            Recording::parse("youtube_music/abcdefghijk")
                .unwrap()
                .import_key(),
            "abcdefghijk"
        );
        for invalid in [
            "yandex/../34",
            "youtube_music/12-34",
            "youtube/abcdefghijk",
            "unknown/abcdefghijk",
            "yandex/1-2-3",
            "album/2",
            "42",
        ] {
            assert!(Recording::parse(invalid).is_none());
        }
    }
}

use super::*;

fn valid_yandex_playlist(playlist: &str, page: &str) -> bool {
    page.is_empty() && (matches!(playlist, "" | "likes") || catalog_id(playlist))
}

pub(super) async fn list(
    State(pool): State<PgPool>,
    Extension(imports): Extension<Arc<Imports>>,
    headers: HeaderMap,
    Json(fields): Json<HashMap<String, String>>,
) -> Result<impl IntoResponse, StatusCode> {
    let (account_id, _) = music_session(&pool, &headers).await?;
    let provider = match fields.get("provider").map(String::as_str) {
        Some(YOUTUBE) => YOUTUBE,
        Some(YANDEX) => YANDEX,
        _ => return Err(StatusCode::UNPROCESSABLE_ENTITY),
    };
    let playlist = fields.get("playlist").cloned().unwrap_or_default();
    let page = fields.get("page").cloned().unwrap_or_default();
    if provider == YANDEX && !valid_yandex_playlist(&playlist, &page) {
        return Err(StatusCode::UNPROCESSABLE_ENTITY);
    }
    let credential = accounts::resolve(&pool, &imports, account_id, provider)
        .await?
        .ok_or(StatusCode::PRECONDITION_REQUIRED)?;
    let _permit = imports.searches.try_acquire().map_err(busy)?;
    let result =
        grpc::playlists(&imports, account_id, provider, credential, playlist, page).await?;
    let lists = result
        .playlists
        .into_iter()
        .map(|list| {
            JsonValue::Object(
                [
                    ("id".into(), list.id.into()),
                    ("name".into(), list.name.into()),
                    ("count".into(), list.count.into()),
                ]
                .into_iter()
                .collect(),
            )
        })
        .collect();
    Ok((
        [(header::CACHE_CONTROL, "no-store")],
        Json(HashMap::from([
            ("playlists", JsonValue::Array(lists)),
            ("tracks", result.tracks.into()),
            ("unavailable", result.unavailable.into()),
            ("next", result.next.into()),
        ])),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn yandex_playlist_selection_accepts_likes_and_numeric_ids() {
        for id in ["", "likes", "42"] {
            assert!(valid_yandex_playlist(id, ""));
            assert!(!valid_yandex_playlist(id, "next"));
        }
        assert!(!valid_yandex_playlist("likes/42", ""));
        assert!(!valid_yandex_playlist("other", ""));
    }
}

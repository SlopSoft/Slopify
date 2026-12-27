use super::*;

pub(super) fn upstream(error: tonic::Status) -> StatusCode {
    match error.code() {
        Code::InvalidArgument => StatusCode::UNPROCESSABLE_ENTITY,
        Code::NotFound => StatusCode::NOT_FOUND,
        Code::DeadlineExceeded | Code::Cancelled => StatusCode::GATEWAY_TIMEOUT,
        Code::ResourceExhausted | Code::FailedPrecondition => StatusCode::SERVICE_UNAVAILABLE,
        _ => BAD_GATEWAY,
    }
}

pub(super) async fn callback(
    imports: &Imports,
    query: String,
) -> Result<proto::LoginStatus, StatusCode> {
    let status = timeout(
        SEARCH_TIMEOUT,
        imports
            .downloader
            .clone()
            .google_callback(proto::CallbackRequest { query }),
    )
    .await
    .map_err(|_| StatusCode::GATEWAY_TIMEOUT)?
    .map_err(upstream)?
    .into_inner();
    Ok(status)
}

pub(super) async fn login(
    imports: &Imports,
    provider: &str,
    account_id: i64,
    session: String,
    action: &str,
    credential: Option<proto::Credential>,
) -> Result<proto::LoginStatus, StatusCode> {
    let mut request = Request::new(proto::LoginRequest {
        action: action.to_owned(),
        account_id,
        session,
        credential,
    });
    request.set_timeout(SEARCH_TIMEOUT);
    let status = timeout(SEARCH_TIMEOUT, async {
        let mut client = imports.downloader.clone();
        if provider == YOUTUBE {
            client.google_login(request).await
        } else {
            client.yandex_login(request).await
        }
    })
    .await
    .map_err(|_| StatusCode::GATEWAY_TIMEOUT)?
    .map_err(upstream)?
    .into_inner();
    Ok(status)
}

pub(super) async fn playlists(
    imports: &Imports,
    account_id: i64,
    provider: &str,
    credential: proto::Credential,
    playlist: String,
    page: String,
) -> Result<proto::PlaylistPage, StatusCode> {
    let mut request = Request::new(proto::PlaylistRequest {
        account_id,
        credential: Some(credential),
        provider: provider.into(),
        playlist,
        page,
    });
    request.set_timeout(SEARCH_TIMEOUT);
    let result = timeout(
        SEARCH_TIMEOUT,
        imports
            .downloader
            .clone()
            .max_decoding_message_size(1024 * 1024)
            .playlists(request),
    )
    .await
    .map_err(|_| StatusCode::GATEWAY_TIMEOUT)?
    .map_err(upstream)?
    .into_inner();
    Ok(result)
}

pub(super) async fn download(
    client: &DownloaderClient<Channel>,
    id: &str,
    account_id: i64,
    credential: Option<proto::Credential>,
) -> Result<Streaming<DownloadPart>, StatusCode> {
    let (track, album) = yandex_ids(id).unwrap_or_default();
    let mut request = Request::new(DownloadRequest {
        video_id: if track.is_empty() {
            id.to_owned()
        } else {
            String::new()
        },
        yandex_id: track.to_owned(),
        album_id: album.to_owned(),
        credential: if track.is_empty() { None } else { credential },
        account_id,
    });
    request.set_timeout(DOWNLOAD_TIMEOUT);
    client
        .clone()
        .download(request)
        .await
        .map(tonic::Response::into_inner)
        .map_err(upstream)
}

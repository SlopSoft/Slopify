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

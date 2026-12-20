use std::{
    fmt::Display,
    time::{Instant, SystemTime, UNIX_EPOCH},
};

use axum::{
    extract::{MatchedPath, Request},
    http::{Method, StatusCode},
    middleware::Next,
    response::Response,
};

pub fn timestamp_ms() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis()
}

macro_rules! log {
    ($($arg:tt)*) => {
        eprintln!("timestamp_ms={} service=api {}", $crate::logging::timestamp_ms(), format_args!($($arg)*))
    };
}
pub(crate) use log;

// Only include numeric IDs on known catalog routes. Never log the raw URL.
fn resource(route: &str, path: &str) -> String {
    let (key, index) = match route {
        "/library/artists/{id}/photo" => ("artist_id", 3),
        "/library/albums/{id}/cover"
        | "/library/albums/{id}/tracks"
        | "/library/albums/{id}/edit" => ("album_id", 3),
        "/library/tracks/{id}/audio" | "/me/ratings/{id}" => ("track_id", 3),
        "/playlists/{id}" => ("playlist_id", 2),
        _ => return String::new(),
    };
    path.split('/')
        .nth(index)
        .and_then(|id| id.parse::<i64>().ok())
        .map(|id| format!(" {key}={id}"))
        .unwrap_or_default()
}

struct Access {
    start: Instant,
    method: &'static str,
    route: Option<MatchedPath>,
    resource: String,
    status: Option<StatusCode>,
}

// A client may disconnect while the handler is still running.
impl Drop for Access {
    fn drop(&mut self) {
        let route = self.route.as_ref().map_or("unmatched", MatchedPath::as_str);
        let status = self.status.as_ref().map_or("aborted", StatusCode::as_str);
        log!(
            "method={} route={route} status={status} duration_ms={}{}",
            self.method,
            self.start.elapsed().as_millis(),
            self.resource
        );
    }
}

pub async fn http(request: Request, next: Next) -> Response {
    let route = request.extensions().get::<MatchedPath>();
    let mut access = Access {
        start: Instant::now(),
        // Extension methods and unmatched paths can contain arbitrary input.
        method: match *request.method() {
            Method::GET => "GET",
            Method::HEAD => "HEAD",
            Method::POST => "POST",
            Method::PUT => "PUT",
            Method::PATCH => "PATCH",
            Method::DELETE => "DELETE",
            Method::OPTIONS => "OPTIONS",
            Method::CONNECT => "CONNECT",
            Method::TRACE => "TRACE",
            _ => "OTHER",
        },
        route: route.cloned(),
        resource: route
            .map(|r| resource(r.as_str(), request.uri().path()))
            .unwrap_or_default(),
        status: None,
    };
    let response = next.run(request).await;
    access.status = Some(response.status());
    response
}

pub async fn action<T, E>(
    name: impl Display,
    work: impl Future<Output = Result<T, E>>,
) -> Result<T, E> {
    action_with(work, |_| name).await
}

pub async fn action_with<T, E, D: Display>(
    work: impl Future<Output = Result<T, E>>,
    describe: impl FnOnce(&Result<T, E>) -> D,
) -> Result<T, E> {
    let start = Instant::now();
    let result = work.await;
    let name = describe(&result);
    let status = if result.is_ok() { "ok" } else { "error" };
    log!(
        "action={name} status={status} duration_ms={}",
        start.elapsed().as_millis()
    );
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_known_numeric_resources_are_logged() {
        let route = "/library/artists/{id}/photo";
        assert_eq!(
            resource(route, "/library/artists/42/photo"),
            " artist_id=42"
        );
        assert_eq!(resource(route, "/library/artists/secret/photo"), "");
        assert_eq!(resource("/unknown/{id}", "/unknown/123"), "");
    }
}

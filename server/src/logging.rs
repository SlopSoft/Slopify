use std::{
    fmt::Display,
    net::SocketAddr,
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

use axum::{
    extract::{ConnectInfo, MatchedPath, Request},
    http::{Method, StatusCode, header},
    middleware::Next,
    response::Response,
};

pub fn timestamp() -> String {
    format_timestamp(
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default(),
    )
}

fn format_timestamp(elapsed: Duration) -> String {
    let seconds = elapsed.as_secs();
    let days = seconds / 86_400;
    // The Gregorian leap-year pattern repeats every 400 years.
    let mut year = 1970 + 400 * (days / 146_097);
    let mut day = days % 146_097;
    let leap = loop {
        let leap =
            year.is_multiple_of(4) && (!year.is_multiple_of(100) || year.is_multiple_of(400));
        let length = 365 + u64::from(leap);
        if day < length {
            break leap;
        }
        day -= length;
        year += 1;
    };
    let mut month = 1;
    for length in [
        31,
        28 + u64::from(leap),
        31,
        30,
        31,
        30,
        31,
        31,
        30,
        31,
        30,
        31,
    ] {
        if day < length {
            break;
        }
        day -= length;
        month += 1;
    }
    format!(
        "{year:04}-{month:02}-{:02}T{:02}:{:02}:{:02}.{:03}Z",
        day + 1,
        seconds / 3600 % 24,
        seconds / 60 % 60,
        seconds % 60,
        elapsed.subsec_millis()
    )
}

macro_rules! log {
    ($($arg:tt)*) => {
        eprintln!("timestamp={} service=api {}", $crate::logging::timestamp(), format_args!($($arg)*))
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

#[derive(Clone, Copy)]
pub struct LoginUser(pub i64);

fn login_fields(request: &Request) -> String {
    let ip = request
        .extensions()
        .get::<ConnectInfo<SocketAddr>>()
        .map(|peer| peer.0.ip().to_string())
        .unwrap_or_else(|| "unknown".into());
    let agent = request
        .headers()
        .get(header::USER_AGENT)
        .and_then(|value| value.to_str().ok())
        .unwrap_or("unknown");
    // HeaderValue::to_str only accepts visible ASCII and tabs.
    let agent = &agent[..agent.len().min(512)];
    format!(" action=login ip_address={ip} user_agent={agent:?}")
}

struct Access {
    start: Instant,
    method: &'static str,
    route: Option<MatchedPath>,
    fields: String,
    login: bool,
    user: Option<LoginUser>,
    status: Option<StatusCode>,
}

// A client may disconnect while the handler is still running.
impl Drop for Access {
    fn drop(&mut self) {
        let route = self.route.as_ref().map_or("unmatched", MatchedPath::as_str);
        let status = self.status.as_ref().map_or("aborted", StatusCode::as_str);
        if self.login {
            let id = self
                .user
                .map(|user| user.0.to_string())
                .unwrap_or_else(|| "unknown".into());
            self.fields.push_str(" user_id=");
            self.fields.push_str(&id);
        }
        log!(
            "method={} route={route} status={status} duration_ms={}{}",
            self.method,
            self.start.elapsed().as_millis(),
            self.fields
        );
    }
}

pub async fn http(request: Request, next: Next) -> Response {
    let route = request.extensions().get::<MatchedPath>();
    let login = request.method() == Method::POST
        && matches!(
            route.map(MatchedPath::as_str),
            Some("/session" | "/session/qr/redeem")
        );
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
        login,
        user: None,
        fields: if login {
            login_fields(&request)
        } else {
            route
                .map(|r| resource(r.as_str(), request.uri().path()))
                .unwrap_or_default()
        },
        status: None,
    };
    let response = next.run(request).await;
    access.status = Some(response.status());
    if login {
        access.user = response.extensions().get::<LoginUser>().copied();
    }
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
    fn timestamps_are_utc_with_milliseconds() {
        for (ms, expected) in [
            (0, "1970-01-01T00:00:00.000Z"),
            (951_868_799_999, "2000-02-29T23:59:59.999Z"),
            (1_797_746_400_123, "2026-12-20T06:00:00.123Z"),
            (4_107_542_400_001, "2100-03-01T00:00:00.001Z"),
        ] {
            assert_eq!(format_timestamp(Duration::from_millis(ms)), expected);
        }
    }

    #[test]
    fn login_uses_peer_and_quotes_the_agent() {
        let request = Request::builder()
            .extension(ConnectInfo("127.0.0.1:1234".parse::<SocketAddr>().unwrap()))
            .header("X-Forwarded-For", "192.0.2.1")
            .header(header::USER_AGENT, "Client \"test\"")
            .body(axum::body::Body::empty())
            .unwrap();
        assert_eq!(
            login_fields(&request),
            r#" action=login ip_address=127.0.0.1 user_agent="Client \"test\"""#
        );
    }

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

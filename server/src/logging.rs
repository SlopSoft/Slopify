use std::time::Instant;

use axum::{
    extract::{MatchedPath, Request},
    http::{Method, StatusCode},
    middleware::Next,
    response::Response,
};

struct Access {
    start: Instant,
    method: &'static str,
    route: Option<MatchedPath>,
    status: Option<StatusCode>,
}

// A client may disconnect while the handler is still running.
impl Drop for Access {
    fn drop(&mut self) {
        let route = self.route.as_ref().map_or("unmatched", MatchedPath::as_str);
        let status = self.status.as_ref().map_or("aborted", StatusCode::as_str);
        eprintln!(
            "service=api method={} route={route} status={status} duration_ms={}",
            self.method,
            self.start.elapsed().as_millis()
        );
    }
}

pub async fn http(request: Request, next: Next) -> Response {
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
        route: request.extensions().get().cloned(),
        status: None,
    };
    let response = next.run(request).await;
    access.status = Some(response.status());
    response
}

pub async fn action<T, E>(
    name: &'static str,
    work: impl Future<Output = Result<T, E>>,
) -> Result<T, E> {
    let start = Instant::now();
    let result = work.await;
    let status = if result.is_ok() { "ok" } else { "error" };
    eprintln!(
        "service=api action={name} status={status} duration_ms={}",
        start.elapsed().as_millis()
    );
    result
}

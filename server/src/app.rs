use std::{sync::Arc, time::Duration};

use axum::{Router, extract::State, http::StatusCode, routing::get};
use sqlx::PgPool;
use tokio::time::timeout;

use crate::{devices, invitations, library, logging, playlists, ratings, session, setup};

pub(crate) fn routes(
    pool: PgPool,
    roots: library::MediaRoots,
    imports: Option<Arc<library::imports::Imports>>,
    devices: devices::Devices,
) -> Router {
    let app = Router::new()
        .route("/health", get(health))
        .merge(setup::routes())
        .merge(session::routes())
        .merge(devices::routes(devices))
        .merge(playlists::routes())
        .merge(ratings::routes())
        .merge(invitations::routes())
        .merge(library::routes(roots))
        .merge(library::imports::routes(imports))
        .with_state(pool);
    #[cfg(all(feature = "swagger", debug_assertions))]
    let app = app.merge(crate::swagger::routes());
    app.layer(axum::middleware::from_fn(logging::http))
}

async fn health(State(pool): State<PgPool>) -> StatusCode {
    match timeout(
        Duration::from_secs(2),
        sqlx::query("SELECT 1").execute(&pool),
    )
    .await
    {
        Ok(Ok(_)) => StatusCode::OK,
        _ => StatusCode::SERVICE_UNAVAILABLE,
    }
}

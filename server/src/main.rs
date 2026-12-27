use std::{env, error::Error, fs, io, path::PathBuf, time::Duration};

use axum::{Router, extract::State, http::StatusCode, routing::get};
use sqlx::{
    PgPool,
    postgres::{PgConnectOptions, PgPoolOptions},
};
use tokio::{net::TcpListener, time::timeout};

#[cfg(all(feature = "swagger", not(debug_assertions)))]
compile_error!("Swagger requires a dev build with debug assertions enabled");

#[cfg(all(feature = "swagger", debug_assertions))]
mod swagger;

#[cfg(test)]
mod catalog_fixture;
mod devices;
mod invitations;
mod library;
mod logging;
mod playlists;
mod ratings;
mod session;
mod setup;

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let password = fs::read_to_string(env::var_os("POSTGRES_PASSWORD_FILE").ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::NotFound,
            "POSTGRES_PASSWORD_FILE is required",
        )
    })?)?;
    let password = password.trim_end_matches(['\r', '\n']);
    if password.is_empty() {
        return Err(
            io::Error::new(io::ErrorKind::InvalidData, "PostgreSQL password is empty").into(),
        );
    }

    let options = PgConnectOptions::new()
        .host(&env::var("POSTGRES_HOST").unwrap_or_else(|_| "127.0.0.1".into()))
        .username(&env::var("POSTGRES_USER").unwrap_or_else(|_| "postgres".into()))
        .database(&env::var("POSTGRES_DB").unwrap_or_else(|_| "slopify".into()))
        .password(password);
    let pool = PgPoolOptions::new()
        .max_connections(5)
        .connect_with(options)
        .await?;
    logging::action("migrate", sqlx::migrate!().run(&pool)).await?;

    let address = env::var("SLOPIFY_LISTEN_ADDR").unwrap_or_else(|_| "127.0.0.1:8067".into());
    let listener = TcpListener::bind(address).await?;
    let roots = library::MediaRoots {
        local: env::var_os("SLOPIFY_LIBRARY_DIR").map(PathBuf::from),
        archive: env::var_os("SLOPIFY_DOWNLOAD_ARCHIVE").map(PathBuf::from),
    };
    if let Some(root) = &roots.local {
        logging::action("recover_edits", library::recover(&pool, root))
            .await
            .map_err(|_| io::Error::other("Cannot recover library edit"))?;
    }
    // The photo worker starts with the committed catalog, including local tracks.
    logging::action(
        "scan_library",
        library::import_at_startup(&pool, roots.clone()),
    )
    .await?;
    let imports = library::imports::start(
        pool.clone(),
        env::var("SLOPIFY_DOWNLOADER_ENDPOINT").ok(),
        roots.local.clone(),
    )
    .await?;
    setup::log_pending_code(&pool).await?;
    println!(
        "timestamp={} service=api Listening on {}",
        logging::timestamp(),
        listener.local_addr()?
    );
    let app = Router::new()
        .route("/health", get(health))
        .merge(setup::routes())
        .merge(session::routes())
        .merge(devices::routes())
        .merge(playlists::routes())
        .merge(ratings::routes())
        .merge(invitations::routes())
        .merge(library::routes(roots))
        .merge(library::imports::routes(imports))
        .with_state(pool);
    #[cfg(all(feature = "swagger", debug_assertions))]
    let app = app.merge(swagger::routes());
    let app = app.layer(axum::middleware::from_fn(logging::http));
    axum::serve(
        listener,
        app.into_make_service_with_connect_info::<std::net::SocketAddr>(),
    )
    .await?;
    Ok(())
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

use std::{error::Error, io, net::SocketAddr};

use sqlx::postgres::PgPoolOptions;
use tokio::net::TcpListener;

#[cfg(all(feature = "swagger", not(debug_assertions)))]
compile_error!("Swagger requires a dev build with debug assertions enabled");

#[cfg(all(feature = "swagger", debug_assertions))]
mod swagger;

mod app;
#[cfg(test)]
mod catalog_fixture;
mod config;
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
    let config = config::Config::load()?;
    let pool = PgPoolOptions::new()
        .max_connections(5)
        .connect_with(config.database)
        .await?;
    logging::action("migrate", sqlx::migrate!().run(&pool)).await?;

    let listener = TcpListener::bind(config.address).await?;
    let roots = config.roots;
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
    let imports =
        library::imports::start(pool.clone(), config.downloader, roots.local.clone()).await?;
    setup::log_pending_code(&pool).await?;
    let app = app::routes(pool, roots, imports, devices::start());
    println!(
        "timestamp={} service=api Listening on {}",
        logging::timestamp(),
        listener.local_addr()?
    );
    axum::serve(
        listener,
        app.into_make_service_with_connect_info::<SocketAddr>(),
    )
    .await?;
    Ok(())
}

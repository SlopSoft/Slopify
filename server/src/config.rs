use std::{env, fs, io, path::PathBuf};

use sqlx::postgres::PgConnectOptions;

use crate::library::MediaRoots;

pub(crate) struct Config {
    pub database: PgConnectOptions,
    pub address: String,
    pub roots: MediaRoots,
    pub downloader: Option<String>,
}

impl Config {
    pub fn load() -> io::Result<Self> {
        let password =
            fs::read_to_string(env::var_os("POSTGRES_PASSWORD_FILE").ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::NotFound,
                    "POSTGRES_PASSWORD_FILE is required",
                )
            })?)?;
        let password = password.trim_end_matches(['\r', '\n']);
        if password.is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "PostgreSQL password is empty",
            ));
        }

        let database = PgConnectOptions::new()
            .host(&env::var("POSTGRES_HOST").unwrap_or_else(|_| "127.0.0.1".into()))
            .username(&env::var("POSTGRES_USER").unwrap_or_else(|_| "postgres".into()))
            .database(&env::var("POSTGRES_DB").unwrap_or_else(|_| "slopify".into()))
            .password(password);

        Ok(Self {
            database,
            address: env::var("SLOPIFY_LISTEN_ADDR").unwrap_or_else(|_| "127.0.0.1:8067".into()),
            roots: MediaRoots {
                local: env::var_os("SLOPIFY_LIBRARY_DIR").map(PathBuf::from),
                archive: env::var_os("SLOPIFY_DOWNLOAD_ARCHIVE").map(PathBuf::from),
            },
            downloader: env::var("SLOPIFY_DOWNLOADER_ENDPOINT").ok(),
        })
    }
}

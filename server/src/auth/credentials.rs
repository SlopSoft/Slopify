use std::collections::HashMap;

use argon2::{
    Argon2, PasswordHash, PasswordHasher, PasswordVerifier,
    password_hash::{SaltString, rand_core::OsRng},
};
use axum::http::StatusCode;
use sqlx::PgPool;
use tokio::sync::{Semaphore, SemaphorePermit};

const INVALID: StatusCode = StatusCode::UNPROCESSABLE_ENTITY;
const INTERNAL: StatusCode = StatusCode::INTERNAL_SERVER_ERROR;
static PASSWORD_SLOTS: Semaphore = Semaphore::const_new(2);
// Matching the registration cost keeps unknown usernames on the same verification path.
const DUMMY_HASH: &str = "$argon2id$v=19$m=19456,t=2,p=1$AAAAAAAAAAAAAAAAAAAAAA$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";

fn password_slot() -> Result<SemaphorePermit<'static>, StatusCode> {
    PASSWORD_SLOTS
        .try_acquire()
        .map_err(|_| StatusCode::TOO_MANY_REQUESTS)
}

pub(super) struct Credentials {
    pub username: String,
    pub password: String,
}

impl Credentials {
    fn parse(mut fields: HashMap<String, String>) -> Option<Self> {
        let username = fields.remove("username")?;
        let password = fields.remove("password")?;
        if !fields.is_empty() || username.chars().count() > 64 || password.chars().count() > 128 {
            return None;
        }
        Some(Self { username, password })
    }

    pub(super) fn registration(fields: HashMap<String, String>) -> Option<Self> {
        let credentials = Self::parse(fields)?;
        let username = &credentials.username;
        if username.trim() != username
            || username.chars().any(char::is_control)
            || !(3..=32).contains(&username.chars().count())
            || credentials.password.chars().count() < 16
        {
            return None;
        }
        Some(credentials)
    }
}

#[derive(sqlx::FromRow)]
pub(super) struct Account {
    pub id: i64,
    pub username: String,
    pub is_admin: bool,
}

pub(super) async fn authenticate(
    pool: &PgPool,
    fields: HashMap<String, String>,
) -> Result<Account, StatusCode> {
    let Credentials { username, password } = Credentials::parse(fields).ok_or(INVALID)?;
    let slot = password_slot()?;
    let account: Option<(i64, String, bool)> =
        sqlx::query_as("SELECT id, password_hash, is_admin FROM accounts WHERE username = $1")
            .bind(&username)
            .fetch_optional(pool)
            .await
            .map_err(|_| INTERNAL)?;
    let (id, hash, is_admin) = account.map_or_else(
        || (None, DUMMY_HASH.to_owned(), false),
        |(id, hash, is_admin)| (Some(id), hash, is_admin),
    );
    let valid = tokio::task::spawn_blocking(move || {
        let _permit = slot;
        let parsed = PasswordHash::new(&hash).map_err(|_| INTERNAL)?;
        Ok::<_, StatusCode>(
            Argon2::default()
                .verify_password(password.as_bytes(), &parsed)
                .is_ok(),
        )
    })
    .await
    .map_err(|_| INTERNAL)??;
    let id = id.filter(|_| valid).ok_or(StatusCode::UNAUTHORIZED)?;
    Ok(Account {
        id,
        username,
        is_admin,
    })
}

pub(super) async fn hash_password(password: String) -> Result<String, StatusCode> {
    let slot = password_slot()?;
    tokio::task::spawn_blocking(move || {
        let _permit = slot;
        let salt = SaltString::generate(&mut OsRng);
        Argon2::default()
            .hash_password(password.as_bytes(), &salt)
            .map(|hash| hash.to_string())
    })
    .await
    .map_err(|_| INTERNAL)?
    .map_err(|_| INTERNAL)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn registration_and_login_share_two_password_slots() {
        let _first = password_slot().unwrap();
        let _second = password_slot().unwrap();
        let pool = PgPool::connect_lazy("postgres://localhost").unwrap();
        let fields = HashMap::from([
            ("username".into(), "alice".into()),
            ("password".into(), "password".into()),
        ]);
        assert!(matches!(
            authenticate(&pool, fields).await,
            Err(StatusCode::TOO_MANY_REQUESTS)
        ));
        assert_eq!(
            hash_password("password".into()).await,
            Err(StatusCode::TOO_MANY_REQUESTS)
        );
    }

    #[test]
    fn login_accepts_legacy_names_and_short_passwords() {
        let fields = |name_len, password_len| {
            HashMap::from([
                ("username".into(), "я".repeat(name_len)),
                ("password".into(), "🎧".repeat(password_len)),
            ])
        };
        assert!(Credentials::parse(fields(1, 1)).is_some());
        assert!(Credentials::parse(fields(64, 128)).is_some());
        assert!(Credentials::parse(fields(65, 16)).is_none());
        assert!(Credentials::parse(fields(3, 129)).is_none());
    }

    #[test]
    fn registration_counts_unicode_characters_at_both_limits() {
        let valid = |name_len, password_len| {
            Credentials::registration(HashMap::from([
                ("username".into(), "я".repeat(name_len)),
                ("password".into(), "🎧".repeat(password_len)),
            ]))
            .is_some()
        };
        assert!(!valid(2, 16));
        assert!(valid(3, 16));
        assert!(valid(32, 128));
        assert!(!valid(33, 16));
        assert!(!valid(3, 15));
        assert!(!valid(3, 129));
    }
}

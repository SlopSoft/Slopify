use axum::{
    Router,
    extract::DefaultBodyLimit,
    http::{HeaderMap, StatusCode, header},
};
use sqlx::{PgPool, postgres::PgExecutor};

mod credentials;
mod invitations;
mod session;
mod setup;

pub(crate) use setup::log_pending_code;

pub(crate) fn routes() -> Router<PgPool> {
    Router::new()
        .merge(setup::routes())
        .merge(session::routes())
        .merge(invitations::routes())
        .layer(DefaultBodyLimit::max(4096))
}

fn bearer(headers: &HeaderMap) -> Result<&str, StatusCode> {
    headers
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.split_once(' '))
        .filter(|(scheme, t)| {
            scheme.eq_ignore_ascii_case("Bearer")
                && t.len() == 64
                && t.bytes().all(|b| b.is_ascii_hexdigit())
        })
        .map(|(_, t)| t)
        .ok_or(StatusCode::UNAUTHORIZED)
}

// Keep legacy identifiers stable and distinct. Neither is the stored session key.
pub(crate) enum SessionUse {
    Player,
    Music,
}

pub(crate) async fn session_identity(
    pool: &PgPool,
    headers: &HeaderMap,
    purpose: SessionUse,
) -> Result<(i64, String), StatusCode> {
    let prefix: &[u8] = match purpose {
        SessionUse::Player => b"player",
        SessionUse::Music => b"",
    };
    sqlx::query_as(
        "SELECT account_id, encode(sha256($2::bytea || token_hash), 'hex')
         FROM sessions WHERE token_hash = sha256(convert_to($1,'UTF8')) AND expires_at > now()",
    )
    .bind(bearer(headers)?)
    .bind(prefix)
    .fetch_optional(pool)
    .await
    .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
    .ok_or(StatusCode::UNAUTHORIZED)
}

pub(crate) async fn authenticated_username(
    pool: &PgPool,
    headers: &HeaderMap,
) -> Result<String, StatusCode> {
    sqlx::query_scalar(
        "SELECT a.username FROM accounts a JOIN sessions s ON s.account_id = a.id
         WHERE s.token_hash = sha256(convert_to($1, 'UTF8')) AND s.expires_at > now()",
    )
    .bind(bearer(headers)?)
    .fetch_optional(pool)
    .await
    .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
    .ok_or(StatusCode::UNAUTHORIZED)
}

pub(crate) async fn require_admin(pool: &PgPool, headers: &HeaderMap) -> Result<(), StatusCode> {
    check_admin(pool, bearer(headers)?).await
}

// Invitations check the role inside their transaction. Library edits check it before reading JSON.
async fn check_admin<'c>(db: impl PgExecutor<'c>, token: &str) -> Result<(), StatusCode> {
    let admin = sqlx::query_scalar(
        "SELECT a.is_admin FROM accounts a JOIN sessions s ON s.account_id = a.id
         WHERE s.token_hash = sha256(convert_to($1, 'UTF8')) AND s.expires_at > now()",
    )
    .bind(token)
    .fetch_optional(db)
    .await
    .map_err(|error| {
        crate::logging::log!("Admin session lookup: {error}");
        StatusCode::INTERNAL_SERVER_ERROR
    })?;
    match admin {
        Some(true) => Ok(()),
        Some(false) => Err(StatusCode::FORBIDDEN),
        None => Err(StatusCode::UNAUTHORIZED),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn identities_are_scoped_and_expire_together(pool: PgPool) {
        crate::catalog_fixture::seed(&pool).await;
        let headers = crate::catalog_fixture::headers("1");
        let player = session_identity(&pool, &headers, SessionUse::Player)
            .await
            .unwrap();
        let music = session_identity(&pool, &headers, SessionUse::Music)
            .await
            .unwrap();
        assert_eq!(player.0, music.0);
        assert_ne!(player.1, music.1);
        assert_eq!(
            authenticated_username(&pool, &headers).await.unwrap(),
            "alice"
        );
        assert_eq!(
            require_admin(&pool, &headers).await,
            Err(StatusCode::FORBIDDEN)
        );
        sqlx::query("UPDATE sessions SET expires_at = now()")
            .execute(&pool)
            .await
            .unwrap();
        assert_eq!(
            require_admin(&pool, &headers).await,
            Err(StatusCode::UNAUTHORIZED)
        );
        for purpose in [SessionUse::Player, SessionUse::Music] {
            assert_eq!(
                session_identity(&pool, &headers, purpose).await,
                Err(StatusCode::UNAUTHORIZED)
            );
        }
        assert_eq!(
            authenticated_username(&pool, &headers).await,
            Err(StatusCode::UNAUTHORIZED)
        );
    }
}

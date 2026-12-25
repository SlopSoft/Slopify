use std::collections::HashMap;

use argon2::{Argon2, PasswordHash, PasswordVerifier};
use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, State},
    http::{HeaderMap, StatusCode, header},
    response::IntoResponse,
    routing::post,
};
use sqlx::{PgPool, Postgres, Transaction, types::JsonValue};
use tokio::sync::Semaphore;

pub(crate) static PASSWORD_SLOTS: Semaphore = Semaphore::const_new(2);
// Matching the registration cost keeps unknown usernames on the same verification path.
const DUMMY_HASH: &str = "$argon2id$v=19$m=19456,t=2,p=1$AAAAAAAAAAAAAAAAAAAAAA$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";

pub fn routes() -> Router<PgPool> {
    Router::new()
        .route("/session", post(login).get(current).delete(logout))
        .route("/session/qr", post(issue_qr))
        .route("/session/qr/status", post(qr_status))
        .route("/session/qr/revoke", post(revoke_qr))
        .route("/session/qr/redeem", post(redeem_qr))
        .layer(DefaultBodyLimit::max(4096))
}

async fn login(
    State(pool): State<PgPool>,
    Json(mut fields): Json<HashMap<String, String>>,
) -> Result<impl IntoResponse, StatusCode> {
    let invalid = StatusCode::UNPROCESSABLE_ENTITY;
    let internal = StatusCode::INTERNAL_SERVER_ERROR;
    let username = fields.remove("username").ok_or(invalid)?;
    let password = fields.remove("password").ok_or(invalid)?;
    if !fields.is_empty() || username.chars().count() > 64 || password.chars().count() > 128 {
        return Err(invalid);
    }
    let slot = PASSWORD_SLOTS
        .try_acquire()
        .map_err(|_| StatusCode::TOO_MANY_REQUESTS)?;
    let account: Option<(i64, String, bool)> =
        sqlx::query_as("SELECT id, password_hash, is_admin FROM accounts WHERE username = $1")
            .bind(&username)
            .fetch_optional(&pool)
            .await
            .map_err(|_| internal)?;
    let (id, hash, is_admin) = account.map_or_else(
        || (None, DUMMY_HASH.to_owned(), false),
        |(id, hash, is_admin)| (Some(id), hash, is_admin),
    );
    let valid = tokio::task::spawn_blocking(move || {
        let _permit = slot;
        let parsed = PasswordHash::new(&hash).map_err(|_| internal)?;
        Ok::<_, StatusCode>(
            Argon2::default()
                .verify_password(password.as_bytes(), &parsed)
                .is_ok(),
        )
    })
    .await
    .map_err(|_| internal)??;
    let id = id.filter(|_| valid).ok_or(StatusCode::UNAUTHORIZED)?;
    let tx = pool.begin().await.map_err(|_| internal)?;
    create_session(tx, id, username, is_admin).await
}

async fn issue_qr(
    State(pool): State<PgPool>,
    headers: HeaderMap,
) -> Result<impl IntoResponse, StatusCode> {
    let code: String = sqlx::query_scalar(
        "WITH qr AS MATERIALIZED (SELECT gen_random_uuid()::text AS code)
         UPDATE sessions SET quick_login_hash = sha256(convert_to(qr.code,'UTF8')),
             quick_login_until = now() + interval '60 seconds'
         FROM qr WHERE token_hash = sha256(convert_to($1,'UTF8')) AND expires_at > now()
         RETURNING qr.code",
    )
    .bind(bearer(&headers)?)
    .fetch_optional(&pool)
    .await
    .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
    .ok_or(StatusCode::UNAUTHORIZED)?;
    Ok((
        StatusCode::CREATED,
        [(header::CACHE_CONTROL, "no-store")],
        Json(HashMap::from([("code", code)])),
    ))
}

fn qr_code(mut fields: HashMap<String, String>) -> Result<String, StatusCode> {
    fields
        .remove("code")
        .filter(|code| fields.is_empty() && code.len() == 36)
        .ok_or(StatusCode::UNPROCESSABLE_ENTITY)
}

async fn qr_status(
    State(pool): State<PgPool>,
    headers: HeaderMap,
    Json(fields): Json<HashMap<String, String>>,
) -> Result<StatusCode, StatusCode> {
    let active: bool = sqlx::query_scalar(
        "SELECT EXISTS (SELECT 1 FROM sessions
         WHERE token_hash = sha256(convert_to($1,'UTF8'))
         AND quick_login_hash = sha256(convert_to($2,'UTF8'))
         AND quick_login_until > now() AND expires_at > now())",
    )
    .bind(bearer(&headers)?)
    .bind(qr_code(fields)?)
    .fetch_one(&pool)
    .await
    .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    Ok(if active {
        StatusCode::NO_CONTENT
    } else {
        StatusCode::GONE
    })
}

async fn revoke_qr(
    State(pool): State<PgPool>,
    headers: HeaderMap,
    Json(fields): Json<HashMap<String, String>>,
) -> Result<StatusCode, StatusCode> {
    // A delayed dismissal must not revoke a newer QR from the same session.
    sqlx::query(
        "UPDATE sessions SET quick_login_hash = NULL, quick_login_until = NULL
         WHERE token_hash = sha256(convert_to($1,'UTF8'))
         AND quick_login_hash = sha256(convert_to($2,'UTF8'))",
    )
    .bind(bearer(&headers)?)
    .bind(qr_code(fields)?)
    .execute(&pool)
    .await
    .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    Ok(StatusCode::NO_CONTENT)
}

async fn redeem_qr(
    State(pool): State<PgPool>,
    Json(fields): Json<HashMap<String, String>>,
) -> Result<impl IntoResponse, StatusCode> {
    let internal = StatusCode::INTERNAL_SERVER_ERROR;
    let code = qr_code(fields)?;
    let mut tx = pool.begin().await.map_err(|_| internal)?;
    // Consume and issue in one transaction so only one scanner can succeed.
    let (id, username, is_admin): (i64, String, bool) = sqlx::query_as(
        "UPDATE sessions s SET quick_login_hash = NULL, quick_login_until = NULL
         FROM accounts a WHERE a.id = s.account_id
         AND s.quick_login_hash = sha256(convert_to($1,'UTF8'))
         AND s.quick_login_until > clock_timestamp() AND s.expires_at > clock_timestamp()
         RETURNING a.id, a.username, a.is_admin",
    )
    .bind(code)
    .fetch_optional(&mut *tx)
    .await
    .map_err(|_| internal)?
    .ok_or(StatusCode::UNAUTHORIZED)?;
    create_session(tx, id, username, is_admin).await
}

async fn create_session(
    mut tx: Transaction<'_, Postgres>,
    id: i64,
    username: String,
    is_admin: bool,
) -> Result<impl IntoResponse, StatusCode> {
    let internal = StatusCode::INTERNAL_SERVER_ERROR;
    sqlx::query("DELETE FROM sessions WHERE expires_at <= now()")
        .execute(&mut *tx)
        .await
        .map_err(|_| internal)?;
    let token: String = sqlx::query_scalar(
        "SELECT encode(uuid_send(gen_random_uuid()) || uuid_send(gen_random_uuid()), 'hex')",
    )
    .fetch_one(&mut *tx)
    .await
    .map_err(|_| internal)?;
    sqlx::query(
        "INSERT INTO sessions (token_hash, account_id) VALUES (sha256(convert_to($1, 'UTF8')), $2)",
    )
    .bind(&token)
    .bind(id)
    .execute(&mut *tx)
    .await
    .map_err(|_| internal)?;
    tx.commit().await.map_err(|_| internal)?;
    Ok((
        StatusCode::CREATED,
        axum::Extension(crate::logging::LoginUser(id)),
        [(header::CACHE_CONTROL, "no-store")],
        Json(HashMap::from([
            ("token", JsonValue::String(token)),
            ("username", JsonValue::String(username)),
            ("is_admin", JsonValue::Bool(is_admin)),
        ])),
    ))
}

pub(crate) fn bearer(headers: &HeaderMap) -> Result<&str, StatusCode> {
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

async fn current(
    State(pool): State<PgPool>,
    headers: HeaderMap,
) -> Result<impl IntoResponse, StatusCode> {
    let username = authenticated_username(&pool, &headers).await?;
    Ok((
        [(header::CACHE_CONTROL, "no-store")],
        Json(HashMap::from([("username", username)])),
    ))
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

async fn logout(State(pool): State<PgPool>, headers: HeaderMap) -> Result<StatusCode, StatusCode> {
    sqlx::query("DELETE FROM sessions WHERE token_hash=sha256(convert_to($1,'UTF8'))")
        .bind(bearer(&headers)?)
        .execute(&pool)
        .await
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    Ok(StatusCode::NO_CONTENT)
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::body::to_bytes;

    fn auth(token: &str) -> HeaderMap {
        let mut headers = HeaderMap::new();
        headers.insert(
            header::AUTHORIZATION,
            format!("Bearer {token}").parse().unwrap(),
        );
        headers
    }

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
        sqlx::query("UPDATE sessions SET expires_at = now()")
            .execute(&pool)
            .await
            .unwrap();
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

    async fn body(result: impl IntoResponse) -> JsonValue {
        let response = result.into_response();
        assert_eq!(response.status(), StatusCode::CREATED);
        assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");
        let bytes = to_bytes(response.into_body(), 4096).await.unwrap();
        std::str::from_utf8(&bytes).unwrap().parse().unwrap()
    }

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn quick_login_is_single_use_and_bound_to_issuer(pool: PgPool) {
        sqlx::raw_sql(
            "INSERT INTO accounts(username,password_hash,is_admin) VALUES ('alice','x',true);
             INSERT INTO sessions(token_hash,account_id) VALUES (sha256(convert_to(repeat('a',64),'UTF8')),1);",
        ).execute(&pool).await.unwrap();
        let headers = auth(&"a".repeat(64));
        let state = State(pool.clone());
        let issue = || async {
            let qr = body(issue_qr(state.clone(), headers.clone()).await.unwrap()).await;
            Json(HashMap::from([(
                "code".into(),
                qr["code"].as_str().unwrap().to_owned(),
            )]))
        };
        let redeem = |code| redeem_qr(state.clone(), code);
        assert!(matches!(
            issue_qr(state.clone(), auth(&"b".repeat(64))).await,
            Err(StatusCode::UNAUTHORIZED)
        ));
        let status = |code| qr_status(state.clone(), headers.clone(), code);
        let old = issue().await;
        let fresh = issue().await;
        assert_eq!(status(old.clone()).await.unwrap(), StatusCode::GONE);
        assert_eq!(status(fresh.clone()).await.unwrap(), StatusCode::NO_CONTENT);
        assert_eq!(
            qr_status(state.clone(), auth(&"b".repeat(64)), fresh.clone())
                .await
                .unwrap(),
            StatusCode::GONE
        );
        assert!(matches!(
            redeem(old.clone()).await,
            Err(StatusCode::UNAUTHORIZED)
        ));
        revoke_qr(state.clone(), headers.clone(), old)
            .await
            .unwrap();
        let (one, two) = tokio::join!(redeem(fresh.clone()), redeem(fresh.clone()));
        assert_eq!(status(fresh).await.unwrap(), StatusCode::GONE);
        let success = match (one, two) {
            (Ok(response), Err(StatusCode::UNAUTHORIZED))
            | (Err(StatusCode::UNAUTHORIZED), Ok(response)) => response,
            _ => panic!("exactly one scan must succeed"),
        };
        let session = body(success).await;
        assert_eq!(session["username"], "alice");
        assert_eq!(session["is_admin"], true);
        let token = session["token"].as_str().unwrap();
        assert_ne!(token, "a".repeat(64));
        let revoked = issue().await;
        revoke_qr(state.clone(), headers.clone(), revoked.clone())
            .await
            .unwrap();
        assert!(matches!(
            redeem(revoked).await,
            Err(StatusCode::UNAUTHORIZED)
        ));
        let expired = issue().await;
        sqlx::query(
            "UPDATE sessions SET quick_login_until=now() WHERE quick_login_hash IS NOT NULL",
        )
        .execute(&pool)
        .await
        .unwrap();
        assert_eq!(status(expired.clone()).await.unwrap(), StatusCode::GONE);
        assert!(matches!(
            redeem(expired).await,
            Err(StatusCode::UNAUTHORIZED)
        ));
        let pending = issue().await;
        logout(state.clone(), headers).await.unwrap();
        assert!(matches!(
            redeem(pending).await,
            Err(StatusCode::UNAUTHORIZED)
        ));
        assert_eq!(
            authenticated_username(&pool, &auth(token)).await.unwrap(),
            "alice"
        );
    }
}

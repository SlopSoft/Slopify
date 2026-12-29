use std::collections::HashMap;

use axum::{
    Json, Router,
    extract::State,
    http::{HeaderMap, StatusCode, header},
    response::IntoResponse,
    routing::post,
};
use sqlx::PgPool;

use super::{
    bearer, check_admin,
    credentials::{Credentials, hash_password},
};

const INTERNAL: StatusCode = StatusCode::INTERNAL_SERVER_ERROR;

pub(super) fn routes() -> Router<PgPool> {
    Router::new()
        .route("/invitations", post(create))
        .route("/accounts", post(register))
}

async fn create(
    State(pool): State<PgPool>,
    headers: HeaderMap,
) -> Result<impl IntoResponse, StatusCode> {
    let token = bearer(&headers)?;
    let mut tx = pool.begin().await.map_err(|_| INTERNAL)?;
    check_admin(&mut *tx, token).await?;

    sqlx::query("DELETE FROM invitations WHERE expires_at <= now()")
        .execute(&mut *tx)
        .await
        .map_err(|_| INTERNAL)?;
    let code: String = sqlx::query_scalar("SELECT gen_random_uuid()::text")
        .fetch_one(&mut *tx)
        .await
        .map_err(|_| INTERNAL)?;
    sqlx::query("INSERT INTO invitations (code_hash) VALUES (sha256(convert_to($1, 'UTF8')))")
        .bind(&code)
        .execute(&mut *tx)
        .await
        .map_err(|_| INTERNAL)?;
    tx.commit().await.map_err(|_| INTERNAL)?;
    Ok((
        StatusCode::CREATED,
        [(header::CACHE_CONTROL, "no-store")],
        Json(HashMap::from([("code", code)])),
    ))
}

async fn register(
    State(pool): State<PgPool>,
    Json(mut fields): Json<HashMap<String, String>>,
) -> Result<StatusCode, StatusCode> {
    let code = fields
        .remove("code")
        .ok_or(StatusCode::UNPROCESSABLE_ENTITY)?;
    let Credentials { username, password } =
        Credentials::registration(fields).ok_or(StatusCode::UNPROCESSABLE_ENTITY)?;
    if code.len() != 36 {
        return Err(StatusCode::FORBIDDEN);
    }
    let valid: bool = sqlx::query_scalar(
        "SELECT EXISTS (SELECT 1 FROM invitations
         WHERE code_hash = sha256(convert_to($1, 'UTF8')) AND expires_at > now())",
    )
    .bind(&code)
    .fetch_one(&pool)
    .await
    .map_err(|_| INTERNAL)?;
    if !valid {
        return Err(StatusCode::FORBIDDEN);
    }
    let hash = hash_password(password).await?;
    let mut tx = pool.begin().await.map_err(|_| INTERNAL)?;
    let consumed = sqlx::query(
        "DELETE FROM invitations
         WHERE code_hash = sha256(convert_to($1, 'UTF8')) AND expires_at > clock_timestamp()",
    )
    .bind(code)
    .execute(&mut *tx)
    .await
    .map_err(|_| INTERNAL)?
    .rows_affected();
    if consumed == 0 {
        return Err(StatusCode::FORBIDDEN);
    }
    sqlx::query("INSERT INTO accounts (username, password_hash) VALUES ($1, $2)")
        .bind(username)
        .bind(hash)
        .execute(&mut *tx)
        .await
        .map_err(|error| match error.as_database_error() {
            Some(error) if error.is_unique_violation() => StatusCode::CONFLICT,
            _ => INTERNAL,
        })?;
    tx.commit().await.map_err(|_| INTERNAL)?;
    Ok(StatusCode::CREATED)
}

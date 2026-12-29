use std::collections::HashMap;

use axum::{
    Json, Router,
    extract::State,
    http::{StatusCode, header},
    response::IntoResponse,
    routing::get,
};
use sqlx::PgPool;

use super::credentials::{Credentials, hash_password};

pub(super) fn routes() -> Router<PgPool> {
    Router::new().route("/setup", get(status).post(register))
}

pub(crate) async fn log_pending_code(pool: &PgPool) -> Result<(), sqlx::Error> {
    let code: Option<String> = sqlx::query_scalar("SELECT code::text FROM admin_setup")
        .fetch_optional(pool)
        .await?;
    if let Some(code) = code {
        println!(
            "timestamp={} service=api First administrator setup code: {code}",
            crate::logging::timestamp()
        );
    }
    Ok(())
}

async fn setup_required(pool: &PgPool) -> Result<bool, StatusCode> {
    sqlx::query_scalar("SELECT EXISTS (SELECT 1 FROM admin_setup)")
        .fetch_one(pool)
        .await
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)
}

async fn status(State(pool): State<PgPool>) -> Result<impl IntoResponse, StatusCode> {
    let required = setup_required(&pool).await?;
    Ok((
        [(header::CACHE_CONTROL, "no-store")],
        Json(HashMap::from([("registration_required", required)])),
    ))
}

async fn register(
    State(pool): State<PgPool>,
    Json(mut fields): Json<HashMap<String, String>>,
) -> Result<StatusCode, StatusCode> {
    let invalid = StatusCode::UNPROCESSABLE_ENTITY;
    let internal = StatusCode::INTERNAL_SERVER_ERROR;
    let code = fields.remove("code").ok_or(invalid)?;
    let Credentials { username, password } = Credentials::registration(fields).ok_or(invalid)?;

    let mut tx = pool.begin().await.map_err(|_| internal)?;
    // Concurrent registrations contend for this single row. Rollback restores the code.
    let consumed = sqlx::query("DELETE FROM admin_setup WHERE code::text = $1")
        .bind(code)
        .execute(&mut *tx)
        .await
        .map_err(|_| internal)?
        .rows_affected();
    if consumed == 0 {
        tx.rollback().await.map_err(|_| internal)?;
        return Err(if setup_required(&pool).await? {
            StatusCode::FORBIDDEN
        } else {
            StatusCode::CONFLICT
        });
    }

    let hash = hash_password(password).await?;
    sqlx::query("INSERT INTO accounts (username, password_hash, is_admin) VALUES ($1, $2, true)")
        .bind(username)
        .bind(hash)
        .execute(&mut *tx)
        .await
        .map_err(|_| internal)?;
    tx.commit().await.map_err(|_| internal)?;
    Ok(StatusCode::CREATED)
}

use std::collections::HashMap;

use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, Path, State},
    http::{HeaderMap, StatusCode, header},
    response::IntoResponse,
    routing::get,
};
use sqlx::{PgPool, types::JsonValue};

use crate::session::authenticated_username;

const INVALID: StatusCode = StatusCode::UNPROCESSABLE_ENTITY;
const INTERNAL: StatusCode = StatusCode::INTERNAL_SERVER_ERROR;

pub fn routes() -> Router<PgPool> {
    Router::new()
        .route("/playlists", get(list).post(create))
        .route("/playlists/{id}", get(tracks).post(edit))
        .layer(DefaultBodyLimit::max(2048))
}

fn response(items: Vec<JsonValue>) -> impl IntoResponse {
    ([(header::CACHE_CONTROL, "no-store")], Json(items))
}

async fn list(
    State(pool): State<PgPool>,
    headers: HeaderMap,
) -> Result<impl IntoResponse, StatusCode> {
    let user = authenticated_username(&pool, &headers).await?;
    let rows = sqlx::query_scalar(
        "SELECT jsonb_build_object('id', p.id, 'name', p.name, 'owner', a.username,
            'members', ARRAY(SELECT u.username FROM playlist_members m
                JOIN accounts u ON u.id=m.account_id WHERE m.playlist_id=p.id ORDER BY u.username))
         FROM playlists p JOIN accounts a ON a.id=p.owner_id
         WHERE a.username=$1 OR EXISTS (SELECT FROM playlist_members m
            JOIN accounts u ON u.id=m.account_id WHERE m.playlist_id=p.id AND u.username=$1)
         ORDER BY p.name, p.id",
    )
    .bind(user)
    .fetch_all(&pool)
    .await
    .map_err(|_| INTERNAL)?;
    Ok(response(rows))
}

fn name(value: &str) -> Result<&str, StatusCode> {
    let value = value.trim();
    if value.is_empty() || value.chars().count() > 100 || value.contains(char::is_control) {
        return Err(INVALID);
    }
    Ok(value)
}

async fn create(
    State(pool): State<PgPool>,
    headers: HeaderMap,
    Json(fields): Json<HashMap<String, String>>,
) -> Result<Json<i64>, StatusCode> {
    let user = authenticated_username(&pool, &headers).await?;
    if fields.len() != 1 {
        return Err(INVALID);
    }
    let title = name(fields.get("name").ok_or(INVALID)?)?;
    let id = sqlx::query_scalar(
        "INSERT INTO playlists(owner_id,name)
         SELECT id,$2 FROM accounts WHERE username=$1 RETURNING id",
    )
    .bind(user)
    .bind(title)
    .fetch_one(&pool)
    .await
    .map_err(|_| INTERNAL)?;
    Ok(Json(id))
}

// Serialize changes per playlist, then check membership against the latest committed state.
async fn access(
    pool: &PgPool,
    headers: &HeaderMap,
    id: i64,
    write: bool,
) -> Result<(sqlx::Transaction<'static, sqlx::Postgres>, bool), StatusCode> {
    let user = authenticated_username(pool, headers).await?;
    let mut tx = pool.begin().await.map_err(|_| INTERNAL)?;
    let query = if write {
        "SELECT owner_id FROM playlists WHERE id=$1 FOR UPDATE"
    } else {
        "SELECT owner_id FROM playlists WHERE id=$1 FOR SHARE"
    };
    let owner: i64 = sqlx::query_scalar(query)
        .bind(id)
        .fetch_optional(&mut *tx)
        .await
        .map_err(|_| INTERNAL)?
        .ok_or(StatusCode::NOT_FOUND)?;
    let is_owner = sqlx::query_scalar(
        "SELECT id=$2 FROM accounts WHERE username=$1 AND
         (id=$2 OR EXISTS (SELECT FROM playlist_members
                          WHERE playlist_id=$3 AND account_id=accounts.id))",
    )
    .bind(user)
    .bind(owner)
    .bind(id)
    .fetch_optional(&mut *tx)
    .await
    .map_err(|_| INTERNAL)?
    .ok_or(StatusCode::NOT_FOUND)?;
    Ok((tx, is_owner))
}

async fn tracks(
    State(pool): State<PgPool>,
    Path(id): Path<i64>,
    headers: HeaderMap,
) -> Result<impl IntoResponse, StatusCode> {
    let (mut tx, _) = access(&pool, &headers, id, false).await?;
    let rows = sqlx::query_scalar(
        "SELECT song FROM library_songs t
         JOIN playlist_tracks pt ON pt.track_id=t.id
         WHERE pt.playlist_id=$1 ORDER BY pt.position",
    )
    .bind(id)
    .fetch_all(&mut *tx)
    .await
    .map_err(|_| INTERNAL)?;
    tx.commit().await.map_err(|_| INTERNAL)?;
    Ok(response(rows))
}

async fn edit(
    State(pool): State<PgPool>,
    Path(id): Path<i64>,
    headers: HeaderMap,
    Json(fields): Json<HashMap<String, String>>,
) -> Result<StatusCode, StatusCode> {
    if fields.len() != 1 {
        return Err(INVALID);
    }
    let (key, value) = fields.into_iter().next().ok_or(INVALID)?;
    let (mut tx, owner) = access(&pool, &headers, id, true).await?;
    let change = parse_change(&key, &value, owner)?;
    apply(&mut tx, id, change).await?;
    tx.commit().await.map_err(|_| INTERNAL)?;
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Debug, PartialEq)]
enum Change<'a> {
    Rename(&'a str),
    Delete,
    Invite(&'a str),
    Revoke(&'a str),
    Add(i64),
    Remove(i64),
    Move { track: i64, up: bool },
}

// Only parse the payload after checking access, including for unknown commands.
fn parse_change<'a>(action: &str, value: &'a str, owner: bool) -> Result<Change<'a>, StatusCode> {
    let track = || value.parse::<i64>().map_err(|_| INVALID);
    match action {
        "add" => Ok(Change::Add(track()?)),
        "remove" => Ok(Change::Remove(track()?)),
        "up" | "down" => Ok(Change::Move {
            track: track()?,
            up: action == "up",
        }),
        _ if !owner => Err(StatusCode::FORBIDDEN),
        "rename" => Ok(Change::Rename(name(value)?)),
        "delete" if value.is_empty() => Ok(Change::Delete),
        "invite" => Ok(Change::Invite(value)),
        "revoke" => Ok(Change::Revoke(value)),
        _ => Err(INVALID),
    }
}

async fn apply(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    id: i64,
    change: Change<'_>,
) -> Result<(), StatusCode> {
    let query = match change {
        Change::Rename(title) => sqlx::query("UPDATE playlists SET name=$2 WHERE id=$1")
            .bind(id)
            .bind(title),
        Change::Delete => sqlx::query("DELETE FROM playlists WHERE id=$1").bind(id),
        Change::Invite(user) => sqlx::query(
            "INSERT INTO playlist_members SELECT $1,id FROM accounts
             WHERE username=$2 AND id<>(SELECT owner_id FROM playlists WHERE id=$1)
             ON CONFLICT DO NOTHING",
        )
        .bind(id)
        .bind(user),
        Change::Revoke(user) => sqlx::query(
            "DELETE FROM playlist_members WHERE playlist_id=$1
             AND account_id=(SELECT id FROM accounts WHERE username=$2)",
        )
        .bind(id)
        .bind(user),
        Change::Add(track) => sqlx::query(
            "INSERT INTO playlist_tracks(playlist_id,track_id) SELECT $1,id FROM tracks WHERE id=$2
             ON CONFLICT (playlist_id,track_id) DO NOTHING",
        )
        .bind(id)
        .bind(track),
        Change::Remove(track) => {
            sqlx::query("DELETE FROM playlist_tracks WHERE playlist_id=$1 AND track_id=$2")
                .bind(id)
                .bind(track)
        }
        Change::Move { track, up } => sqlx::query(
            "WITH current_track AS (
                SELECT position FROM playlist_tracks WHERE playlist_id=$1 AND track_id=$2
             ),
             neighbor AS (SELECT position FROM playlist_tracks WHERE playlist_id=$1 AND
                CASE WHEN $3 THEN position<(SELECT position FROM current_track)
                     ELSE position>(SELECT position FROM current_track) END
                ORDER BY CASE WHEN $3 THEN -position ELSE position END LIMIT 1)
             UPDATE playlist_tracks t
             SET position=CASE WHEN t.track_id=$2 THEN n.position ELSE c.position END
             FROM current_track c, neighbor n
             WHERE t.playlist_id=$1 AND t.position IN (c.position,n.position)",
        )
        .bind(id)
        .bind(track)
        .bind(up),
    };
    let result = query.execute(&mut **tx).await.map_err(|_| INTERNAL)?;
    if result.rows_affected() == 0 {
        return Err(StatusCode::CONFLICT);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::catalog_fixture::{headers, seed};

    #[test]
    fn member_commands_preserve_permission_and_validation_order() {
        assert_eq!(
            parse_change("rename", "", false),
            Err(StatusCode::FORBIDDEN)
        );
        assert_eq!(parse_change("rename", "", true), Err(INVALID));
        assert_eq!(
            parse_change("unknown", "", false),
            Err(StatusCode::FORBIDDEN)
        );
        assert_eq!(parse_change("delete", "x", true), Err(INVALID));
        assert_eq!(parse_change("add", "x", false), Err(INVALID));
        assert_eq!(
            parse_change("down", "42", false),
            Ok(Change::Move {
                track: 42,
                up: false
            })
        );
    }

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn revoked_member_cannot_edit_after_waiting_for_a_lock(pool: PgPool) {
        seed(&pool).await;
        sqlx::raw_sql(
            "INSERT INTO playlists(owner_id,name) VALUES (1,'Mix');
             INSERT INTO playlist_members(playlist_id,account_id) VALUES (1,2);",
        )
        .execute(&pool)
        .await
        .unwrap();
        let (mut owner, _) = access(&pool, &headers("1"), 1, true).await.unwrap();
        apply(&mut owner, 1, Change::Revoke("bob")).await.unwrap();
        let pid: i32 = sqlx::query_scalar("SELECT pg_backend_pid()")
            .fetch_one(&mut *owner)
            .await
            .unwrap();
        let member = tokio::spawn(edit(
            State(pool.clone()),
            Path(1),
            headers("2"),
            Json(HashMap::from([("add".to_owned(), "1".to_owned())])),
        ));
        // Wait for the member's query to actually block before committing the revocation.
        tokio::time::timeout(std::time::Duration::from_secs(5), async {
            loop {
                let blocked: bool = sqlx::query_scalar(
                    "SELECT EXISTS(SELECT FROM pg_stat_activity WHERE datname=current_database()
                     AND $1=ANY(pg_blocking_pids(pid)))",
                )
                .bind(pid)
                .fetch_one(&pool)
                .await
                .unwrap();
                if blocked {
                    break;
                }
                tokio::time::sleep(std::time::Duration::from_millis(10)).await;
            }
        })
        .await
        .unwrap();
        owner.commit().await.unwrap();
        assert_eq!(member.await.unwrap(), Err(StatusCode::NOT_FOUND));
        let count: i64 = sqlx::query_scalar("SELECT count(*) FROM playlist_tracks")
            .fetch_one(&pool)
            .await
            .unwrap();
        assert_eq!(count, 0);
    }

    #[test]
    fn playlist_names() {
        assert_eq!(name("  Микс  "), Ok("Микс"));
        assert_eq!(name("  "), Err(INVALID));
        assert_eq!(name("a\nb"), Err(INVALID));
        assert!(name(&"я".repeat(100)).is_ok());
        assert_eq!(name(&"я".repeat(101)), Err(INVALID));
    }

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn collaboration(pool: PgPool) {
        seed(&pool).await;
        let fields =
            |key: &str, value: &str| Json(HashMap::from([(key.to_owned(), value.to_owned())]));
        let Json(id) = create(State(pool.clone()), headers("1"), fields("name", "Mix"))
            .await
            .unwrap();
        let change = |user: &str, key: &str, value: &str| {
            edit(
                State(pool.clone()),
                Path(id),
                headers(user),
                fields(key, value),
            )
        };
        assert_eq!(change("2", "add", "1").await, Err(StatusCode::NOT_FOUND));
        change("1", "invite", "bob").await.unwrap();
        assert_eq!(change("2", "delete", "").await, Err(StatusCode::FORBIDDEN));
        change("1", "add", "1").await.unwrap();
        change("2", "add", "2").await.unwrap();
        change("2", "add", "3").await.unwrap();
        assert_eq!(change("2", "add", "3").await, Err(StatusCode::CONFLICT));
        change("1", "remove", "2").await.unwrap();
        change("2", "up", "3").await.unwrap();
        let order: Vec<i64> =
            sqlx::query_scalar("SELECT track_id FROM playlist_tracks ORDER BY position")
                .fetch_all(&pool)
                .await
                .unwrap();
        assert_eq!(order, [3, 1]);
        change("1", "revoke", "bob").await.unwrap();
        assert!(matches!(
            tracks(State(pool.clone()), Path(id), headers("2")).await,
            Err(StatusCode::NOT_FOUND)
        ));
        assert_eq!(change("2", "remove", "1").await, Err(StatusCode::NOT_FOUND));
    }
}

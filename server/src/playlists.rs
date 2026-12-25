use std::collections::HashMap;

use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, Path, State},
    http::{HeaderMap, StatusCode, header},
    response::IntoResponse,
    routing::{get, post},
};
use sqlx::{PgPool, types::JsonValue};

use crate::session::authenticated_username;

const INVALID: StatusCode = StatusCode::UNPROCESSABLE_ENTITY;
const INTERNAL: StatusCode = StatusCode::INTERNAL_SERVER_ERROR;

pub fn routes() -> Router<PgPool> {
    Router::new()
        .route("/me/ratings", get(ratings))
        .route("/me/ratings/{id}", post(rate))
        .route("/me/liked", get(liked))
        .route("/library/wave", get(wave))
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

async fn ratings(
    State(pool): State<PgPool>,
    headers: HeaderMap,
) -> Result<impl IntoResponse, StatusCode> {
    let user = authenticated_username(&pool, &headers).await?;
    let rows = sqlx::query_scalar(
        "SELECT jsonb_build_object('id', track_id, 'liked', liked)
         FROM track_ratings WHERE account_id=(SELECT id FROM accounts WHERE username=$1)",
    )
    .bind(user)
    .fetch_all(&pool)
    .await
    .map_err(|_| INTERNAL)?;
    Ok(response(rows))
}

async fn rate(
    State(pool): State<PgPool>,
    Path(id): Path<i64>,
    headers: HeaderMap,
    Json(rating): Json<Option<bool>>,
) -> Result<StatusCode, StatusCode> {
    let user = authenticated_username(&pool, &headers).await?;
    if let Some(liked) = rating {
        sqlx::query(
            "INSERT INTO track_ratings(account_id,track_id,liked)
             SELECT id,$2,$3 FROM accounts WHERE username=$1
             ON CONFLICT (account_id,track_id) DO UPDATE SET liked=excluded.liked, rated_at=now()
             WHERE track_ratings.liked <> excluded.liked",
        )
        .bind(user)
        .bind(id)
        .bind(liked)
        .execute(&pool)
        .await
        .map_err(|e| {
            if e.as_database_error()
                .is_some_and(|db| db.is_foreign_key_violation())
            {
                StatusCode::NOT_FOUND
            } else {
                INTERNAL
            }
        })?;
    } else {
        sqlx::query(
            "DELETE FROM track_ratings WHERE account_id=(SELECT id FROM accounts WHERE username=$1)
             AND track_id=$2",
        )
        .bind(user)
        .bind(id)
        .execute(&pool)
        .await
        .map_err(|_| INTERNAL)?;
    }
    Ok(StatusCode::NO_CONTENT)
}

async fn liked(
    State(pool): State<PgPool>,
    headers: HeaderMap,
) -> Result<impl IntoResponse, StatusCode> {
    let user = authenticated_username(&pool, &headers).await?;
    let rows = sqlx::query_scalar(
        "SELECT song FROM track_ratings r JOIN library_songs s ON s.id=r.track_id
         WHERE r.account_id=(SELECT id FROM accounts WHERE username=$1) AND r.liked
         ORDER BY r.rated_at DESC, r.track_id DESC",
    )
    .bind(user)
    .fetch_all(&pool)
    .await
    .map_err(|_| INTERNAL)?;
    Ok(response(rows))
}

async fn wave(
    State(pool): State<PgPool>,
    headers: HeaderMap,
) -> Result<impl IntoResponse, StatusCode> {
    let user = authenticated_username(&pool, &headers).await?;
    // Exponential races sample without replacement, with 25% more weight for likes.
    let rows = sqlx::query_scalar(
        "SELECT song FROM (
            SELECT t.id, -ln(1 - random()) / CASE WHEN r.liked THEN 1.25 ELSE 1 END AS rank
            FROM tracks t LEFT JOIN track_ratings r ON r.track_id=t.id
                AND r.account_id=(SELECT id FROM accounts WHERE username=$1)
            WHERE r.liked IS NOT FALSE
            ORDER BY rank LIMIT 100
         ) sample
         JOIN library_songs USING (id) ORDER BY sample.rank",
    )
    .bind(user)
    .fetch_all(&pool)
    .await
    .map_err(|_| INTERNAL)?;
    Ok(response(rows))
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
    let action = key.as_str();
    if !owner && !matches!(action, "add" | "remove" | "up" | "down") {
        return Err(StatusCode::FORBIDDEN);
    }
    let track = || value.parse::<i64>().map_err(|_| INVALID);
    let query = match action {
        "rename" => sqlx::query("UPDATE playlists SET name=$2 WHERE id=$1")
            .bind(id)
            .bind(name(&value)?),
        "delete" if value.is_empty() => sqlx::query("DELETE FROM playlists WHERE id=$1").bind(id),
        "invite" => sqlx::query(
            "INSERT INTO playlist_members SELECT $1,id FROM accounts
             WHERE username=$2 AND id<>(SELECT owner_id FROM playlists WHERE id=$1)
             ON CONFLICT DO NOTHING",
        )
        .bind(id)
        .bind(&value),
        "revoke" => sqlx::query(
            "DELETE FROM playlist_members WHERE playlist_id=$1
             AND account_id=(SELECT id FROM accounts WHERE username=$2)",
        )
        .bind(id)
        .bind(&value),
        "add" => sqlx::query(
            "INSERT INTO playlist_tracks(playlist_id,track_id) SELECT $1,id FROM tracks WHERE id=$2
             ON CONFLICT (playlist_id,track_id) DO NOTHING",
        )
        .bind(id)
        .bind(track()?),
        "remove" => sqlx::query("DELETE FROM playlist_tracks WHERE playlist_id=$1 AND track_id=$2")
            .bind(id)
            .bind(track()?),
        "up" | "down" => sqlx::query(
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
        .bind(track()?)
        .bind(action == "up"),
        _ => return Err(INVALID),
    };
    let result = query.execute(&mut *tx).await.map_err(|_| INTERNAL)?;
    if result.rows_affected() == 0 {
        return Err(StatusCode::CONFLICT);
    }
    tx.commit().await.map_err(|_| INTERNAL)?;
    Ok(StatusCode::NO_CONTENT)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn playlist_names() {
        assert_eq!(name("  Микс  "), Ok("Микс"));
        assert_eq!(name("  "), Err(INVALID));
        assert_eq!(name("a\nb"), Err(INVALID));
        assert!(name(&"я".repeat(100)).is_ok());
        assert_eq!(name(&"я".repeat(101)), Err(INVALID));
    }

    async fn seed(pool: &PgPool) {
        sqlx::raw_sql(
            "INSERT INTO accounts(username,password_hash) VALUES ('alice','x'),('bob','x');
             INSERT INTO sessions(token_hash,account_id)
                SELECT sha256(convert_to(repeat(id::text,64),'UTF8')),id FROM accounts;
             INSERT INTO artists(name) VALUES ('Artist');
             INSERT INTO albums(artist_credit,title,release_year) VALUES ('Artist','Album',2025);
             INSERT INTO album_artists VALUES (1,1,1);
             INSERT INTO tracks(album_id,title,track_number,audio_path)
                SELECT 1,'Track '||i,i,'path'||i FROM generate_series(1,3) i;",
        )
        .execute(pool)
        .await
        .unwrap();
    }

    fn headers(user: &str) -> HeaderMap {
        let mut headers = HeaderMap::new();
        headers.insert(
            header::AUTHORIZATION,
            format!("Bearer {}", user.repeat(64)).parse().unwrap(),
        );
        headers
    }

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn rating_contract(pool: PgPool) {
        use tokio::{
            io::{AsyncReadExt, AsyncWriteExt},
            net::{TcpListener, TcpStream},
        };

        seed(&pool).await;
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let server = tokio::spawn(async move {
            axum::serve(listener, routes().with_state(pool))
                .await
                .unwrap();
        });
        let send = |request: &'static str, body: &'static str, user: char| async move {
            let mut socket = TcpStream::connect(addr).await.unwrap();
            let token = user.to_string().repeat(64);
            let http = format!(
                "{request} HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nAuthorization: Bearer {token}\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{body}",
                body.len()
            );
            socket.write_all(http.as_bytes()).await.unwrap();
            let mut response = String::new();
            socket.read_to_string(&mut response).await.unwrap();
            response
        };
        for (body, expected) in [
            ("true", r#"[{"id":1,"liked":true}]"#),
            ("false", r#"[{"id":1,"liked":false}]"#),
            ("null", "[]"),
        ] {
            assert!(
                send("POST /me/ratings/1", body, '1')
                    .await
                    .starts_with("HTTP/1.1 204 ")
            );
            let read = send("GET /me/ratings", "", '1').await;
            assert!(read.starts_with("HTTP/1.1 200 "));
            assert!(read.contains("cache-control: no-store"));
            assert!(read.ends_with(expected));
        }
        assert!(
            send("GET /me/ratings", "", '3')
                .await
                .starts_with("HTTP/1.1 401 ")
        );
        assert!(
            send("POST /me/ratings/99", "true", '1')
                .await
                .starts_with("HTTP/1.1 404 ")
        );
        server.abort();
    }

    async fn ids(response: impl IntoResponse) -> Vec<i64> {
        let bytes = axum::body::to_bytes(response.into_response().into_body(), 65536)
            .await
            .unwrap();
        let Json(items) = Json::<Vec<JsonValue>>::from_bytes(&bytes).unwrap();
        items
            .iter()
            .map(|item| item["id"].as_i64().unwrap())
            .collect()
    }

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn personal_ratings(pool: PgPool) {
        seed(&pool).await;
        let set = |id, value| rate(State(pool.clone()), Path(id), headers("1"), Json(value));
        let favorites = |user: &str| liked(State(pool.clone()), headers(user));
        let sample = |user: &str| wave(State(pool.clone()), headers(user));
        assert_eq!(set(99, Some(true)).await, Err(StatusCode::NOT_FOUND));
        set(1, Some(true)).await.unwrap();
        set(2, Some(true)).await.unwrap();
        set(1, Some(true)).await.unwrap();
        assert_eq!(ids(favorites("1").await.unwrap()).await, [2, 1]);
        assert!(ids(favorites("2").await.unwrap()).await.is_empty());
        set(2, Some(false)).await.unwrap();
        assert_eq!(ids(favorites("1").await.unwrap()).await, [1]);
        assert!(!ids(sample("1").await.unwrap()).await.contains(&2));
        assert!(ids(sample("2").await.unwrap()).await.contains(&2));
        set(1, Some(false)).await.unwrap();
        set(3, Some(false)).await.unwrap();
        assert!(ids(sample("1").await.unwrap()).await.is_empty());
        set(1, Some(true)).await.unwrap();
        set(3, None).await.unwrap();
        set(2, None).await.unwrap();
        assert!(ids(sample("1").await.unwrap()).await.contains(&2));
        assert_eq!(
            ids(ratings(State(pool.clone()), headers("1")).await.unwrap()).await,
            [1]
        );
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

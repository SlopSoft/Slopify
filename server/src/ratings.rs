use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, Path, State},
    http::{HeaderMap, StatusCode, header},
    response::IntoResponse,
    routing::{get, post},
};
use sqlx::{PgPool, types::JsonValue};

use crate::session::authenticated_username;

const INTERNAL: StatusCode = StatusCode::INTERNAL_SERVER_ERROR;

pub fn routes() -> Router<PgPool> {
    Router::new()
        .route("/me/ratings", get(ratings))
        .route("/me/ratings/{id}", post(rate))
        .route("/me/liked", get(liked))
        .route("/library/wave", get(wave))
        .layer(DefaultBodyLimit::max(2048))
}

fn response(items: Vec<JsonValue>) -> impl IntoResponse {
    ([(header::CACHE_CONTROL, "no-store")], Json(items))
}

#[derive(Debug, PartialEq)]
enum RatingChange {
    Like,
    Dislike,
    Clear,
}

impl From<Option<bool>> for RatingChange {
    fn from(value: Option<bool>) -> Self {
        match value {
            Some(true) => Self::Like,
            Some(false) => Self::Dislike,
            None => Self::Clear,
        }
    }
}

async fn ratings(
    State(pool): State<PgPool>,
    headers: HeaderMap,
) -> Result<impl IntoResponse, StatusCode> {
    let user = authenticated_username(&pool, &headers).await?;
    let rows = list_ratings(&pool, &user).await.map_err(|_| INTERNAL)?;
    Ok(response(rows))
}

async fn list_ratings(pool: &PgPool, user: &str) -> Result<Vec<JsonValue>, sqlx::Error> {
    sqlx::query_scalar(
        "SELECT jsonb_build_object('id', track_id, 'liked', liked)
         FROM track_ratings WHERE account_id=(SELECT id FROM accounts WHERE username=$1)",
    )
    .bind(user)
    .fetch_all(pool)
    .await
}

async fn rate(
    State(pool): State<PgPool>,
    Path(id): Path<i64>,
    headers: HeaderMap,
    Json(rating): Json<Option<bool>>,
) -> Result<StatusCode, StatusCode> {
    let user = authenticated_username(&pool, &headers).await?;
    let change = RatingChange::from(rating);
    apply_rating(&pool, &user, id, change)
        .await
        .map_err(|error| {
            if error
                .as_database_error()
                .is_some_and(|db| db.is_foreign_key_violation())
            {
                StatusCode::NOT_FOUND
            } else {
                INTERNAL
            }
        })?;
    Ok(StatusCode::NO_CONTENT)
}

async fn apply_rating(
    pool: &PgPool,
    user: &str,
    id: i64,
    change: RatingChange,
) -> Result<(), sqlx::Error> {
    let liked = match change {
        RatingChange::Like => true,
        RatingChange::Dislike => false,
        RatingChange::Clear => {
            sqlx::query(
                "DELETE FROM track_ratings WHERE account_id=(SELECT id FROM accounts WHERE username=$1)
                 AND track_id=$2",
            )
            .bind(user)
            .bind(id)
            .execute(pool)
            .await?;
            return Ok(());
        }
    };
    sqlx::query(
        "INSERT INTO track_ratings(account_id,track_id,liked)
         SELECT id,$2,$3 FROM accounts WHERE username=$1
         ON CONFLICT (account_id,track_id) DO UPDATE SET liked=excluded.liked, rated_at=now()
         WHERE track_ratings.liked <> excluded.liked",
    )
    .bind(user)
    .bind(id)
    .bind(liked)
    .execute(pool)
    .await?;
    Ok(())
}

async fn liked(
    State(pool): State<PgPool>,
    headers: HeaderMap,
) -> Result<impl IntoResponse, StatusCode> {
    let user = authenticated_username(&pool, &headers).await?;
    let rows = liked_tracks(&pool, &user).await.map_err(|_| INTERNAL)?;
    Ok(response(rows))
}

async fn liked_tracks(pool: &PgPool, user: &str) -> Result<Vec<JsonValue>, sqlx::Error> {
    sqlx::query_scalar(
        "SELECT song FROM track_ratings r JOIN library_songs s ON s.id=r.track_id
         WHERE r.account_id=(SELECT id FROM accounts WHERE username=$1) AND r.liked
         ORDER BY r.rated_at DESC, r.track_id DESC",
    )
    .bind(user)
    .fetch_all(pool)
    .await
}

async fn wave(
    State(pool): State<PgPool>,
    headers: HeaderMap,
) -> Result<impl IntoResponse, StatusCode> {
    let user = authenticated_username(&pool, &headers).await?;
    let rows = wave_tracks(&pool, &user).await.map_err(|_| INTERNAL)?;
    Ok(response(rows))
}

async fn wave_tracks(pool: &PgPool, user: &str) -> Result<Vec<JsonValue>, sqlx::Error> {
    // Exponential races sample without replacement, with 25% more weight for likes.
    sqlx::query_scalar(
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
    .fetch_all(pool)
    .await
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::catalog_fixture::{headers, seed};

    #[test]
    fn rating_actions() {
        for (body, expected) in [
            ("true", RatingChange::Like),
            ("false", RatingChange::Dislike),
            ("null", RatingChange::Clear),
        ] {
            let Json(value) = Json::<Option<bool>>::from_bytes(body.as_bytes()).unwrap();
            assert_eq!(RatingChange::from(value), expected);
        }
    }

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn wave_samples_at_most_100_distinct_tracks(pool: PgPool) {
        seed(&pool).await;
        sqlx::query(
            "INSERT INTO tracks(album_id,title,track_number,audio_path)
             SELECT 1,'Track '||i,i,'path'||i FROM generate_series(4,120) i",
        )
        .execute(&pool)
        .await
        .unwrap();
        let mut sample = ids(wave(State(pool), headers("1")).await.unwrap()).await;
        assert_eq!(sample.len(), 100);
        sample.sort_unstable();
        sample.dedup();
        assert_eq!(sample.len(), 100);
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
        assert!(
            send("POST /me/ratings/99", "null", '1')
                .await
                .starts_with("HTTP/1.1 204 ")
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
}

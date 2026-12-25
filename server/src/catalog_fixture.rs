use axum::http::{HeaderMap, header};
use sqlx::PgPool;

pub(crate) async fn seed(pool: &PgPool) {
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

pub(crate) fn headers(user: &str) -> HeaderMap {
    let mut headers = HeaderMap::new();
    headers.insert(
        header::AUTHORIZATION,
        format!("Bearer {}", user.repeat(64)).parse().unwrap(),
    );
    headers
}

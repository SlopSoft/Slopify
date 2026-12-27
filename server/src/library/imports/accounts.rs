use super::*;

pub(super) async fn music_session(
    pool: &PgPool,
    headers: &HeaderMap,
) -> Result<(i64, String), StatusCode> {
    session_identity(pool, headers, SessionUse::Music).await
}

pub(super) const YOUTUBE: &str = "youtube_music";
pub(super) const YANDEX: &str = "yandex_music";

pub(super) async fn google_callback(
    Extension(imports): Extension<Arc<Imports>>,
    axum::extract::RawQuery(query): axum::extract::RawQuery,
) -> Result<impl IntoResponse, StatusCode> {
    let query = query
        .filter(|q| q.len() <= 4096)
        .ok_or(StatusCode::BAD_REQUEST)?;
    let _permit = imports.connections.try_acquire().map_err(busy)?;
    let status = grpc::callback(&imports, query).await?;
    if status.state != "pending" {
        return Err(StatusCode::BAD_REQUEST);
    }
    Ok((
        [
            (header::CACHE_CONTROL, "no-store"),
            (header::REFERRER_POLICY, "no-referrer"),
            (
                header::CONTENT_SECURITY_POLICY,
                "default-src 'none'; frame-ancestors 'none'",
            ),
        ],
        format!(
            "Введите код {} в приложении Slopify на устройстве, где начали вход. Никому не передавайте этот код.",
            status.user_code
        ),
    ))
}

fn google_login_action(action: &str) -> bool {
    if let Some(port) = action.strip_prefix("desktop:") {
        return catalog_id(port) && port.len() <= 5 && port.parse::<u16>().is_ok_and(|n| n >= 1024);
    }
    if let Some((state, code)) = action
        .strip_prefix("complete:")
        .and_then(|s| s.split_once(':'))
    {
        return state.len() == 43
            && youtube_id_chars(state)
            && !code.is_empty()
            && code.len() <= 1024
            && code.bytes().all(|b| b.is_ascii_graphic());
    }
    action
        .strip_prefix("confirm:")
        .is_some_and(|pin| pin.len() == 8 && catalog_id(pin))
}

pub(super) async fn music_login(
    uri: axum::http::Uri,
    State(pool): State<PgPool>,
    Extension(imports): Extension<Arc<Imports>>,
    headers: HeaderMap,
    Json(fields): Json<HashMap<String, String>>,
) -> Result<impl IntoResponse, StatusCode> {
    let (account_id, session) = music_session(&pool, &headers).await?;
    let provider = if uri.path().ends_with("/youtube") {
        YOUTUBE
    } else {
        YANDEX
    };
    let action = fields
        .get("action")
        .ok_or(StatusCode::UNPROCESSABLE_ENTITY)?;
    if !matches!(
        action.as_str(),
        "status" | "start" | "poll" | "cancel" | "disconnect"
    ) && !(provider == YOUTUBE && google_login_action(action))
    {
        return Err(StatusCode::UNPROCESSABLE_ENTITY);
    }
    let status = connection(pool, imports, account_id, session, action.clone(), provider).await?;
    Ok((
        [(header::CACHE_CONTROL, "no-store")],
        Json(HashMap::from([
            ("state", JsonValue::from(status.state)),
            ("code", status.user_code.into()),
            ("interval", status.interval.into()),
            ("remaining", status.remaining.into()),
        ])),
    ))
}

// A refresh token may be single-use. Serialize changes for this account, even
// across API instances. Finish saving the response if an HTTP client leaves.
async fn connection(
    pool: PgPool,
    imports: Arc<Imports>,
    account_id: i64,
    session: String,
    action: String,
    provider: &'static str,
) -> Result<proto::LoginStatus, StatusCode> {
    tokio::spawn(crate::logging::action(
        format!(
            "update_connection account_id={account_id} provider={provider} operation={}",
            action.split(':').next().unwrap_or_default()
        ),
        update_connection(pool, imports, account_id, session, action, provider),
    ))
    .await
    .map_err(internal)?
}

async fn update_connection(
    pool: PgPool,
    imports: Arc<Imports>,
    account_id: i64,
    session: String,
    action: String,
    provider: &'static str,
) -> Result<proto::LoginStatus, StatusCode> {
    let _permit = imports.connections.try_acquire().map_err(busy)?;
    let mut tx = pool.begin().await.map_err(internal)?;
    sqlx::query("SELECT pg_advisory_xact_lock(-$1::bigint)")
        .bind(account_id)
        .execute(&mut *tx)
        .await
        .map_err(internal)?;
    let credential: Option<proto::Credential> = sqlx::query_as(
        "SELECT encrypted_token, nonce, key_version,
                COALESCE(extract(epoch FROM expires_at)::bigint, 0) AS expires_at
         FROM provider_tokens WHERE account_id = $1 AND provider = $2",
    )
    .bind(account_id)
    .bind(provider)
    .fetch_optional(&mut *tx)
    .await
    .map_err(internal)?;
    // A public catalog request must never retrieve another session's pending code.
    if action == "resolve" && credential.is_none() {
        return Ok(proto::LoginStatus::default());
    }
    let operation = if action == "resolve" {
        "status"
    } else {
        &action
    };
    let status = grpc::login(
        &imports,
        provider,
        account_id,
        session,
        operation,
        credential.clone(),
    )
    .await?;
    if (action == "disconnect" && matches!(status.state.as_str(), "idle" | "desktop"))
        || status.state == "expired"
    {
        sqlx::query("DELETE FROM provider_tokens WHERE account_id=$1 AND provider=$2")
            .bind(account_id)
            .bind(provider)
            .execute(&mut *tx)
            .await
            .map_err(internal)?;
    } else if status.state == "connected" {
        let saved = status.credential.as_ref().ok_or(BAD_GATEWAY)?;
        if credential.as_ref() != Some(saved) {
            sqlx::query(
                "INSERT INTO provider_tokens
                     (account_id, provider, encrypted_token, nonce, key_version, expires_at)
                 VALUES ($1, $6, $2, $3, $4, to_timestamp(NULLIF($5::bigint, 0)))
                 ON CONFLICT (account_id, provider) DO UPDATE SET
                     encrypted_token = EXCLUDED.encrypted_token, nonce = EXCLUDED.nonce,
                     key_version = EXCLUDED.key_version, expires_at = EXCLUDED.expires_at",
            )
            .bind(account_id)
            .bind(&saved.encrypted_token)
            .bind(&saved.nonce)
            .bind(saved.key_version)
            .bind(saved.expires_at)
            .bind(provider)
            .execute(&mut *tx)
            .await
            .map_err(internal)?;
        }
    } else if action == "resolve" {
        return Err(StatusCode::SERVICE_UNAVAILABLE);
    }
    tx.commit().await.map_err(internal)?;
    Ok(status)
}

pub(super) async fn credential(
    pool: &PgPool,
    imports: &Arc<Imports>,
    account_id: i64,
) -> Result<Option<proto::Credential>, StatusCode> {
    resolve(pool, imports, account_id, YANDEX).await
}

pub(super) async fn resolve(
    pool: &PgPool,
    imports: &Arc<Imports>,
    account_id: i64,
    provider: &'static str,
) -> Result<Option<proto::Credential>, StatusCode> {
    Ok(connection(
        pool.clone(),
        imports.clone(),
        account_id,
        "internal".into(),
        "resolve".into(),
        provider,
    )
    .await?
    .credential)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn desktop_google_actions_accept_only_ports_and_bounded_callbacks() {
        assert!(google_login_action("desktop:43210"));
        assert!(!google_login_action("desktop:80"));
        assert!(!google_login_action("desktop:65536"));
        assert!(!google_login_action("desktop:example.org:9000"));
        let prefix = format!("complete:{}:", "a".repeat(43));
        assert!(google_login_action(&format!("{prefix}4/code")));
        assert!(!google_login_action(&prefix));
        assert!(!google_login_action("complete:bad:code"));
        assert!(!google_login_action(&format!(
            "{prefix}{}",
            "a".repeat(1025)
        )));
    }

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn music_account_from_session(pool: PgPool) {
        sqlx::raw_sql(
            "INSERT INTO accounts(username,password_hash,is_admin) VALUES ('alice','x',true),('bob','x',false);
             INSERT INTO sessions(token_hash,account_id)
             SELECT sha256(convert_to(repeat(id::text,64),'UTF8')),id FROM accounts;",
        ).execute(&pool).await.unwrap();
        let mut headers = HeaderMap::new();
        assert_eq!(
            music_session(&pool, &headers).await,
            Err(StatusCode::UNAUTHORIZED)
        );
        sqlx::query("INSERT INTO sessions(token_hash, account_id) VALUES (sha256(convert_to(repeat('3',64),'UTF8')),2)")
            .execute(&pool).await.unwrap();
        let mut sessions = Vec::new();
        for (id, expected) in [("1", 1), ("2", 2), ("3", 2)] {
            let token = id.repeat(64);
            headers.insert(
                header::AUTHORIZATION,
                format!("Bearer {token}").parse().unwrap(),
            );
            let (account, session) = music_session(&pool, &headers).await.unwrap();
            assert_eq!(account, expected);
            assert_ne!(session, token);
            assert!(!sessions.contains(&session));
            sessions.push(session);
        }
    }
}

use super::*;

#[derive(sqlx::FromRow)]
struct StoredToken {
    account_id: i64,
    #[sqlx(flatten)]
    credential: proto::Credential,
}

pub(super) async fn run(pool: PgPool, mut client: DownloaderClient<Channel>) {
    loop {
        if crate::logging::action("rotate_tokens", rotate(&pool, &mut client))
            .await
            .is_err()
        {
            crate::logging::log!("Music token rotation incomplete, retrying in one minute");
        }
        tokio::time::sleep(Duration::from_secs(60)).await;
    }
}

async fn rotate(pool: &PgPool, client: &mut DownloaderClient<Channel>) -> Result<(), StatusCode> {
    let version = timeout(
        SEARCH_TIMEOUT,
        client.music_key_version(proto::KeyRequest {}),
    )
    .await
    .map_err(|_| StatusCode::GATEWAY_TIMEOUT)?
    .map_err(upstream)?
    .into_inner()
    .version;
    for provider in ["yandex_music", "youtube_music"] {
        rotate_provider(pool, client, version, provider).await?;
    }
    Ok(())
}

async fn rotate_provider(
    pool: &PgPool,
    client: &mut DownloaderClient<Channel>,
    version: i32,
    provider: &str,
) -> Result<(), StatusCode> {
    let mut after = 0;
    loop {
        let rows: Vec<StoredToken> = sqlx::query_as(
            "SELECT account_id, encrypted_token, nonce, key_version,
                    COALESCE(extract(epoch FROM expires_at)::bigint, 0) AS expires_at
             FROM provider_tokens WHERE provider = $3
               AND key_version < $1 AND account_id > $2
             ORDER BY account_id LIMIT 32",
        )
        .bind(version)
        .bind(after)
        .bind(provider)
        .fetch_all(pool)
        .await
        .map_err(internal)?;
        if rows.is_empty() {
            return Ok(());
        }
        for StoredToken {
            account_id,
            credential,
        } in rows
        {
            after = account_id;
            let request = proto::RekeyRequest {
                provider: provider.into(),
                account_id,
                credential: Some(credential.clone()),
            };
            let saved = match timeout(SEARCH_TIMEOUT, client.rekey_yandex_token(request)).await {
                Ok(Ok(response)) => response.into_inner(),
                Ok(Err(error)) if error.code() == Code::FailedPrecondition => {
                    crate::logging::log!("Cannot decrypt music token for account {account_id}");
                    continue;
                }
                _ => return Err(BAD_GATEWAY),
            };
            if saved.key_version < version || saved.expires_at != credential.expires_at {
                return Err(BAD_GATEWAY);
            }
            // Never overwrite a simultaneous login, refresh or disconnect.
            sqlx::query(
                "UPDATE provider_tokens SET encrypted_token=$1, nonce=$2, key_version=$3
                 WHERE account_id=$4 AND provider=$7 AND key_version=$5 AND nonce=$6",
            )
            .bind(saved.encrypted_token)
            .bind(saved.nonce)
            .bind(saved.key_version)
            .bind(account_id)
            .bind(credential.key_version)
            .bind(credential.nonce)
            .bind(provider)
            .execute(pool)
            .await
            .map_err(internal)?;
        }
    }
}

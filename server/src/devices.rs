use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

use axum::{
    Extension, Json, Router,
    extract::{DefaultBodyLimit, State},
    http::{HeaderMap, StatusCode, header},
    response::IntoResponse,
    routing::post,
};
use sqlx::{PgPool, types::JsonValue as Value};

use crate::session::bearer;

mod transfer;

const INVALID: StatusCode = StatusCode::UNPROCESSABLE_ENTITY;
const INTERNAL: StatusCode = StatusCode::INTERNAL_SERVER_ERROR;
const ONLINE: Duration = Duration::from_secs(10);
const COMMAND_TTL: Duration = Duration::from_secs(5);

struct Device {
    name: String,
    supports_transfer: bool,
    seen: Instant,
    changed: Instant,
    playback: Value,
    commands: Vec<(Instant, Value)>,
}

type Peers = HashMap<String, Device>;
#[derive(Default)]
struct Room {
    peers: Peers,
    transfer: Option<transfer::Transfer>,
}
type Devices = Arc<Mutex<HashMap<i64, Room>>>;

pub fn routes() -> Router<PgPool> {
    let devices = Devices::default();
    let cleanup = devices.clone();
    tokio::spawn(async move {
        loop {
            tokio::time::sleep(ONLINE).await;
            if let Ok(mut accounts) = cleanup.lock() {
                accounts.retain(|account, room| {
                    let peers = &mut room.peers;
                    let before = peers.len();
                    peers.retain(|_, device| device.seen.elapsed() < ONLINE);
                    if before != peers.len() {
                        crate::logging::log!(
                            "action=expire_devices account_id={account} count={}",
                            before - peers.len()
                        );
                    }
                    !peers.is_empty()
                });
            }
        }
    });
    Router::new()
        .route(
            "/player/sync",
            post(sync).layer(DefaultBodyLimit::max(131072)),
        )
        .route("/player/transfer", post(transfer::start))
        .route(
            "/player/queue",
            post(transfer::queue).layer(DefaultBodyLimit::max(131072)),
        )
        .route("/player/command", post(command))
        .layer(DefaultBodyLimit::max(8192))
        .layer(Extension(devices))
}

// Scope the public device identifier to the current session, without exposing
// the bearer token, its database key or the music login session identifier.
async fn identity(pool: &PgPool, headers: &HeaderMap) -> Result<(i64, String), StatusCode> {
    sqlx::query_as(
        "SELECT account_id, encode(sha256('player'::bytea || token_hash), 'hex')
         FROM sessions WHERE token_hash = sha256(convert_to($1,'UTF8')) AND expires_at > now()",
    )
    .bind(bearer(headers)?)
    .fetch_optional(pool)
    .await
    .map_err(|_| INTERNAL)?
    .ok_or(StatusCode::UNAUTHORIZED)
}

fn valid_text(value: &Value, limit: usize) -> bool {
    value
        .as_str()
        .is_some_and(|s| s.chars().count() <= limit && !s.chars().any(char::is_control))
}

fn valid_playback(p: &Value) -> bool {
    p.is_null()
        || (p.as_object().is_some_and(|fields| fields.len() == 12)
            && p["revision"].is_i64()
            && valid_text(&p["title"], 512)
            && valid_text(&p["artist"], 512)
            && valid_text(&p["album"], 512)
            && p["cover"].as_i64().is_some_and(|id| id >= 0)
            && matches!(
                p["status"].as_str(),
                Some("Playing" | "Paused" | "Loading" | "Ended" | "Failed")
            )
            && matches!(p["repeat"].as_str(), Some("Off" | "All" | "One"))
            && ["previous", "next", "shuffle"]
                .iter()
                .all(|key| p[key].is_boolean())
            && ["position", "duration"].iter().all(|key| {
                p[key]
                    .as_i64()
                    .is_some_and(|n| (0..=604_800_000).contains(&n))
            }))
}

async fn sync(
    State(pool): State<PgPool>,
    Extension(devices): Extension<Devices>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> Result<impl IntoResponse, StatusCode> {
    let (account, id) = identity(&pool, &headers).await?;
    let name = body["name"].as_str().ok_or(INVALID)?.trim();
    let playback = body.get("playback").ok_or(INVALID)?;
    if name.is_empty() || !valid_text(&body["name"], 48) || !valid_playback(playback) {
        return Err(INVALID);
    }
    let mut accounts = devices.lock().map_err(|_| INTERNAL)?;
    let room = accounts.entry(account).or_default();
    let peers = &mut room.peers;
    if peers.len() >= 32 && !peers.contains_key(&id) {
        return Err(StatusCode::TOO_MANY_REQUESTS);
    }
    let now = Instant::now();
    let current = peers.entry(id.clone()).or_insert_with(|| Device {
        name: String::new(),
        supports_transfer: false,
        seen: now,
        changed: now,
        playback: Value::Null,
        commands: vec![],
    });
    if current.playback["revision"] != playback["revision"]
        || current.playback["status"] != playback["status"]
    {
        current.changed = now;
    }
    current.name = name.to_owned();
    current.supports_transfer = body["supports_transfer"] == true;
    current.seen = now;
    current.playback = playback.clone();
    let commands = current
        .commands
        .drain(..)
        .filter(|(sent, cmd)| {
            sent.elapsed() < COMMAND_TTL && cmd["revision"] == playback["revision"]
        })
        .map(|(_, cmd)| cmd)
        .collect();
    let mut others: Vec<_> = peers
        .iter()
        .filter(|(key, d)| **key != id && d.seen.elapsed() < ONLINE)
        .collect();
    others.sort_unstable_by_key(|(_, d)| std::cmp::Reverse(d.changed));
    let list = others
        .into_iter()
        .map(|(key, d)| {
            Value::Object(
                [
                    ("id".into(), key.clone().into()),
                    ("name".into(), d.name.clone().into()),
                    ("supports_transfer".into(), d.supports_transfer.into()),
                    ("playback".into(), d.playback.clone()),
                ]
                .into_iter()
                .collect(),
            )
        })
        .collect();
    Ok((
        [(header::CACHE_CONTROL, "no-store")],
        Json(HashMap::from([
            ("self", id.clone().into()),
            ("transfer", transfer::exchange(room, &id, &body)),
            ("devices", Value::Array(list)),
            ("commands", Value::Array(commands)),
        ])),
    ))
}

async fn command(
    State(pool): State<PgPool>,
    Extension(devices): Extension<Devices>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> Result<StatusCode, StatusCode> {
    let (account, id) = identity(&pool, &headers).await?;
    let target = body["target"].as_str().ok_or(INVALID)?;
    if target == id || !body["revision"].is_i64() {
        return Err(INVALID);
    }
    let mut accounts = devices.lock().map_err(|_| INTERNAL)?;
    let peer = accounts
        .get_mut(&account)
        .and_then(|room| room.peers.get_mut(target))
        .filter(|d| d.seen.elapsed() < ONLINE)
        .ok_or(StatusCode::NOT_FOUND)?;
    if peer.playback["revision"] != body["revision"] {
        return Err(StatusCode::CONFLICT);
    }
    let action = body["action"].as_str().ok_or(INVALID)?;
    match action {
        "pause" | "play" | "next" | "previous" | "repeat" | "shuffle" => (),
        "seek"
            if body["position"].as_i64().is_some_and(|n| {
                (0..=peer.playback["duration"].as_i64().unwrap_or(0)).contains(&n)
            }) => {}
        _ => return Err(INVALID),
    }
    peer.commands
        .retain(|(sent, _)| sent.elapsed() < COMMAND_TTL);
    if peer.commands.len() >= 16 {
        return Err(StatusCode::TOO_MANY_REQUESTS);
    }
    let cmd = Value::Object(
        [
            ("action".into(), action.into()),
            ("revision".into(), body["revision"].clone()),
            (
                "position".into(),
                body["position"].as_i64().unwrap_or(0).into(),
            ),
        ]
        .into_iter()
        .collect(),
    );
    peer.commands.push((Instant::now(), cmd));
    drop(accounts);
    crate::logging::log!(
        "action={action} account_id={account} target_device_id={target} status=queued"
    );
    Ok(StatusCode::ACCEPTED)
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::body::to_bytes;

    fn auth(key: char) -> HeaderMap {
        let mut headers = HeaderMap::new();
        let value = format!("Bearer {}", key.to_string().repeat(64));
        headers.insert(header::AUTHORIZATION, value.parse().unwrap());
        headers
    }

    async fn publish(pool: &PgPool, devices: &Devices, key: char, body: &Value) -> Value {
        let response = sync(
            State(pool.clone()),
            Extension(devices.clone()),
            auth(key),
            Json(body.clone()),
        )
        .await
        .unwrap()
        .into_response();
        let bytes = to_bytes(response.into_body(), 8192).await.unwrap();
        std::str::from_utf8(&bytes).unwrap().parse().unwrap()
    }

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn commands_are_private_and_bound_to_the_current_track(pool: PgPool) {
        let (mut playing, idle) = sessions(&pool).await;
        let devices = Devices::default();
        publish(&pool, &devices, 'a', &playing).await;
        let phone = publish(&pool, &devices, 'b', &idle).await;
        let peer = &phone["devices"][0];
        assert_eq!(peer["playback"]["position"], 3500);
        assert!(
            publish(&pool, &devices, 'c', &idle).await["devices"]
                .as_array()
                .unwrap()
                .is_empty()
        );
        let mut cmd: Value = r#"{"action":"next","revision":10}"#.parse().unwrap();
        cmd["target"] = peer["id"].clone();
        let send = |key, body| {
            command(
                State(pool.clone()),
                Extension(devices.clone()),
                auth(key),
                Json(body),
            )
        };
        assert_eq!(send('c', cmd.clone()).await, Err(StatusCode::NOT_FOUND));
        assert_eq!(send('d', cmd.clone()).await, Err(StatusCode::UNAUTHORIZED));
        assert_eq!(send('b', cmd.clone()).await, Ok(StatusCode::ACCEPTED));
        assert_eq!(
            publish(&pool, &devices, 'a', &playing).await["commands"][0]["action"],
            "next"
        );
        assert_eq!(
            publish(&pool, &devices, 'a', &playing).await["commands"],
            Value::Array(vec![])
        );
        send('b', cmd.clone()).await.unwrap();
        playing["playback"]["revision"] = 11.into();
        assert_eq!(
            publish(&pool, &devices, 'a', &playing).await["commands"],
            Value::Array(vec![])
        );
        assert_eq!(send('b', cmd.clone()).await, Err(StatusCode::CONFLICT));
        cmd["revision"] = 11.into();
        cmd["action"] = "seek".into();
        cmd["position"] = 60001.into();
        assert_eq!(send('b', cmd.clone()).await, Err(INVALID));
        cmd["position"] = 21000.into();
        send('b', cmd.clone()).await.unwrap();
        devices
            .lock()
            .unwrap()
            .get_mut(&1)
            .unwrap()
            .peers
            .get_mut(peer["id"].as_str().unwrap())
            .unwrap()
            .seen -= ONLINE;
        assert_eq!(send('b', cmd).await, Err(StatusCode::NOT_FOUND));
    }

    async fn sessions(pool: &PgPool) -> (Value, Value) {
        sqlx::raw_sql(
            "INSERT INTO accounts(username,password_hash) VALUES ('alice','x'),('bob','x');
             INSERT INTO sessions(token_hash,account_id)
             SELECT sha256(convert_to(repeat(k,64),'UTF8')),id FROM (VALUES ('a',1),('b',1),('c',2)) t(k,id);",
        ).execute(pool).await.unwrap();

        let mut playing:Value = r#"{"name":"Laptop","playback":{"revision":10,"title":"Music","artist":"Band","album":"Album",
             "cover":1,"status":"Playing","position":3500,"duration":60000,"next":true,"previous":false,
             "shuffle":false,"repeat":"Off"}}"#.parse().unwrap();
        let mut idle: Value = r#"{"name":"Phone","playback":null}"#.parse().unwrap();

        playing["supports_transfer"] = true.into();
        idle["supports_transfer"] = true.into();
        (playing, idle)
    }

    #[sqlx::test]
    #[ignore = "requires a disposable PostgreSQL instance via DATABASE_URL"]
    async fn transfer_requires_same_account_and_ready_destination(pool: PgPool) {
        let (mut source, idle) = sessions(&pool).await;
        let devices = Devices::default();
        let laptop = publish(&pool, &devices, 'a', &source).await;
        let phone = publish(&pool, &devices, 'b', &idle).await;
        publish(&pool, &devices, 'c', &idle).await;
        let mut request: Value = r#"{"revision":10,"id":20}"#.parse().unwrap();
        request["source"] = laptop["self"].clone();
        request["target"] = phone["self"].clone();
        let start = |key| {
            transfer::start(
                State(pool.clone()),
                Extension(devices.clone()),
                auth(key),
                Json(request.clone()),
            )
        };
        assert_eq!(start('c').await, Err(StatusCode::NOT_FOUND));
        assert_eq!(start('b').await, Ok(StatusCode::ACCEPTED));
        assert_eq!(start('a').await, Err(StatusCode::CONFLICT));
        assert_eq!(
            publish(&pool, &devices, 'a', &source).await["transfer"]["phase"],
            "offer"
        );
        source["offer"] = r#"{"id":20,"tracks":[4,5],"order":[1,0],"index":0}"#
            .parse()
            .unwrap();
        publish(&pool, &devices, 'a', &source).await;
        let prepare = publish(&pool, &devices, 'b', &idle).await;
        assert_eq!(prepare["transfer"]["queue"], source["offer"]);
        assert!(publish(&pool, &devices, 'c', &idle).await["transfer"].is_null());
        let mut dest = idle.clone();
        dest["playback"] = source["playback"].clone();
        dest["playback"]["revision"] = 20.into();
        dest["playback"]["status"] = "Paused".into();
        dest["accepted"] = 20.into();
        publish(&pool, &devices, 'b', &dest).await;
        assert_eq!(
            publish(&pool, &devices, 'a', &source).await["transfer"]["phase"],
            "wait"
        );
        dest["playback"]["status"] = "Playing".into();
        assert_eq!(
            publish(&pool, &devices, 'b', &dest).await["transfer"]["phase"],
            "done"
        );
        assert_eq!(
            publish(&pool, &devices, 'a', &source).await["transfer"]["phase"],
            "finish"
        );
        assert!(publish(&pool, &devices, 'a', &idle).await["transfer"].is_null());
    }
}

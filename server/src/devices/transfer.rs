use super::*;
use crate::library::external::Recording;

const TIMEOUT: Duration = Duration::from_secs(60);
const MAX_TRACKS: usize = 4096;

pub(super) struct Transfer {
    id: i64,
    caller: String,
    source: String,
    target: String,
    revision: i64,
    before: Value,
    started: Instant,
    queue: Option<Value>,
    complete: bool,
}

pub(super) async fn start(
    State(pool): State<PgPool>,
    Extension(devices): Extension<Devices>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> Result<StatusCode, StatusCode> {
    let (account, caller) = identity(&pool, &headers).await?;
    let source = body["source"].as_str().ok_or(INVALID)?;
    let target = body["target"].as_str().ok_or(INVALID)?;
    let revision = body["revision"].as_i64().ok_or(INVALID)?;
    let id = body["id"].as_i64().ok_or(INVALID)?;
    if source == target || id == revision {
        return Err(INVALID);
    }
    let mut accounts = devices.rooms.lock().map_err(|_| INTERNAL)?;
    let room = accounts.get_mut(&account).ok_or(StatusCode::NOT_FOUND)?;
    let online = |key: &str| {
        room.peers
            .get(key)
            .filter(|d| d.seen.elapsed() < ONLINE && d.supports_transfer)
            .ok_or(StatusCode::NOT_FOUND)
    };
    online(&caller)?;
    let from = online(source)?;
    let to = online(target)?;
    if from.playback["revision"] != revision
        || !matches!(from.playback["status"].as_str(), Some("Playing" | "Paused"))
        || to.playback["revision"] == id
        || room
            .transfer
            .as_ref()
            .is_some_and(|t| t.active(&room.peers))
    {
        return Err(StatusCode::CONFLICT);
    }
    room.transfer = Some(Transfer {
        id,
        caller,
        source: source.into(),
        target: target.into(),
        revision,
        before: to.playback["revision"].clone(),
        started: Instant::now(),
        queue: None,
        complete: false,
    });
    Ok(StatusCode::ACCEPTED)
}

fn valid_queue(queue: &Value) -> bool {
    let Some(fields) = queue.as_object() else {
        return false;
    };
    if let Some(preview) = queue["preview"].as_str() {
        return fields
            .keys()
            .all(|k| matches!(k.as_str(), "id" | "preview" | "fallback"))
            && Recording::parse(preview).is_some()
            && fields.get("fallback").is_none_or(|value| {
                matches!(
                    value.as_str().and_then(Recording::parse),
                    Some(Recording::Youtube(_))
                )
            });
    }
    let Some(tracks) = queue["tracks"].as_array() else {
        return false;
    };
    let Some(order) = queue["order"].as_array() else {
        return false;
    };
    let Some(index) = queue["index"].as_u64() else {
        return false;
    };
    if !fields
        .keys()
        .all(|key| matches!(key.as_str(), "id" | "tracks" | "order" | "index" | "wave"))
        || !queue["id"].is_i64()
        || fields.get("wave").is_some_and(|wave| !wave.is_boolean())
        || tracks.is_empty()
        || tracks.len() > MAX_TRACKS
        || index >= tracks.len() as u64
        || order.len() != tracks.len()
        || !tracks.iter().all(|id| id.as_i64().is_some_and(|n| n > 0))
    {
        return false;
    }
    let mut seen = vec![false; tracks.len()];
    for entry in order {
        let Some(n) = entry.as_u64().filter(|n| *n < tracks.len() as u64) else {
            return false;
        };
        if std::mem::replace(&mut seen[n as usize], true) {
            return false;
        }
    }
    true
}

impl Transfer {
    fn active(&self, peers: &Peers) -> bool {
        if self.started.elapsed() >= TIMEOUT {
            return false;
        }
        let Some(source) = peers.get(&self.source) else {
            return false;
        };
        let Some(target) = peers.get(&self.target) else {
            return false;
        };
        source.seen.elapsed() < ONLINE
            && target.seen.elapsed() < ONLINE
            && source.playback["revision"] == self.revision
            && (target.playback["revision"] == self.before
                || target.playback["revision"] == self.id)
            && matches!(
                source.playback["status"].as_str(),
                Some("Playing" | "Paused")
            )
    }

    fn event(&self, phase: &str) -> Value {
        Value::Object(
            [
                ("id".into(), self.id.into()),
                ("phase".into(), phase.into()),
                ("source".into(), self.source.clone().into()),
                ("target".into(), self.target.clone().into()),
                ("revision".into(), self.revision.into()),
            ]
            .into_iter()
            .collect(),
        )
    }
}

pub(super) fn exchange(room: &mut Room, device: &str, body: &Value) -> Value {
    let Some(t) = room.transfer.as_mut() else {
        return Value::Null;
    };
    if !t.active(&room.peers)
        || (body["cancel"] == t.id && (device == t.source || device == t.target))
    {
        room.transfer = None;
        return Value::Null;
    }
    let source = &room.peers[&t.source];
    let target = &room.peers[&t.target];
    if device == t.source {
        if t.complete {
            return t.event("finish");
        }
        if body["offer"]["id"] == t.id {
            if !valid_queue(&body["offer"]) {
                room.transfer = None;
                return Value::Null;
            }
            t.queue = Some(body["offer"].clone());
        }
        return t.event(if t.queue.is_some() { "wait" } else { "offer" });
    }
    if device == t.target && t.queue.is_none() {
        return t.event("wait");
    }
    if device == t.target
        && let Some(queue) = &t.queue
    {
        if target.playback["revision"] == t.id
            && body["accepted"] == t.id
            && target.playback["status"] == source.playback["status"]
        {
            t.complete = true;
        }
        if t.complete {
            return t.event("done");
        }
        let mut event = t.event("prepare");
        if body["receiving"] != t.id {
            event["queue"] = queue.clone();
        }
        let mut position = source.playback["position"].as_i64().unwrap_or_default();
        if source.playback["status"] == "Playing" {
            position += source.seen.elapsed().as_millis() as i64;
        }
        event["position"] = position.into();
        return event;
    }
    if device == t.caller {
        return t.event(if t.complete { "follow" } else { "wait" });
    }
    Value::Null
}

pub(super) async fn queue(
    State(pool): State<PgPool>,
    headers: HeaderMap,
    Json(ids): Json<Vec<i64>>,
) -> Result<impl IntoResponse, StatusCode> {
    identity(&pool, &headers).await?;
    if ids.is_empty() || ids.len() > MAX_TRACKS {
        return Err(INVALID);
    }
    let tracks: Vec<Value> = sqlx::query_scalar(
        "SELECT song FROM unnest($1::bigint[]) WITH ORDINALITY AS q(id, pos)
         JOIN library_songs USING (id) ORDER BY q.pos",
    )
    .bind(&ids)
    .fetch_all(&pool)
    .await
    .map_err(|_| INTERNAL)?;
    if tracks.len() != ids.len() {
        return Err(StatusCode::NOT_FOUND);
    }
    Ok(([(header::CACHE_CONTROL, "no-store")], Json(tracks)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn preview_accepts_recordings_only_and_checks_the_fallback() {
        let mut offer: Value =
            r#"{"id":42,"preview":"yandex/12-34","fallback":"youtube_music/abcdefghijk"}"#
                .parse()
                .unwrap();
        assert!(valid_queue(&offer));
        for invalid in ["yandex/12-34", "album/2", "youtube_music/../abcdefgh"] {
            offer["fallback"] = invalid.into();
            assert!(!valid_queue(&offer));
        }
        offer.as_object_mut().unwrap().remove("fallback");
        for invalid in ["12", "artist/2", "album/MPRE123", "yandex/12-34/audio"] {
            offer["preview"] = invalid.into();
            assert!(!valid_queue(&offer));
        }
    }

    #[test]
    fn queue_order_must_be_a_permutation_even_when_tracks_repeat() {
        let mut offer: Value = r#"{"id":42,"tracks":[1,1],"order":[1,0],"index":0}"#
            .parse()
            .unwrap();
        assert!(valid_queue(&offer));
        offer["wave"] = true.into();
        assert!(valid_queue(&offer));
        offer["order"][1] = 1.into();
        assert!(!valid_queue(&offer));
        offer["order"][1] = 2.into();
        assert!(!valid_queue(&offer));
    }
}

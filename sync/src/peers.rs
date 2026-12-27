//! Links between homes over iroh.
//!
//! Each side of a connection opens two one-way streams: lane 0 for reliable frames (it starts
//! with a Hello), lane 1 for live frames. Only keys on the host list may link. A key not on it
//! that shows an invite is held as a guest (sent nothing of the world) while the hosts vote on
//! adding it; once they approve it is sent the host lists and links like any other host.
//!
//! One link per pair: the newest connection to a peer replaces any older one. The home with the
//! smaller key dials at once; the other dials only after a few seconds without a link. That
//! covers a home that restarted while its peer still holds the dead old link (which would
//! otherwise take until the idle timeout to notice), without both sides racing to dial.

use crate::config::Config;
use crate::frame;
use crate::hub::{Hub, Lane, Outbound};
use crate::pb::{envelope::Body, Envelope, Hello};
use anyhow::{Context, Result};
use iroh::{Endpoint, EndpointAddr, EndpointId, SecretKey, TransportAddr};
use iroh::endpoint::{presets, Connection};
use std::collections::{HashMap, HashSet};
use std::net::SocketAddr;
use std::str::FromStr;
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::sync::broadcast::error::RecvError;

/// Frames waiting for the live lane, about two seconds of poses for a few players.
const LIVE_QUEUE: usize = 512;

pub const ALPN: &[u8] = b"dirtblock/1";
pub const PROTOCOL: u32 = 1;

pub async fn bind(key: SecretKey, cfg: &Config) -> Result<Endpoint> {
    let builder = if cfg.use_relays {
        Endpoint::builder(presets::N0)
    } else {
        Endpoint::builder(presets::Minimal)
    };
    // A home that vanishes (power, network) is noticed in about 4 s instead of iroh's 30: its
    // chunks and mobs pass to the next home that soon.
    let transport = iroh::endpoint::QuicTransportConfig::builder()
        .keep_alive_interval(Duration::from_secs(1))
        .max_idle_timeout(Some(Duration::from_secs(4).try_into().context("idle timeout")?))
        .default_path_keep_alive_interval(Duration::from_secs(1))
        .default_path_max_idle_timeout(Duration::from_secs(4))
        .build();
    let builder = builder
        .transport_config(transport)
        .secret_key(key)
        .alpns(vec![ALPN.to_vec()])
        .bind_addr(SocketAddr::from(([0, 0, 0, 0], cfg.iroh_port)))
        .context("bind address")?;
    Ok(builder.bind().await?)
}

#[derive(Clone)]
struct Net {
    endpoint: Endpoint,
    hub: Hub,
    allowed: Arc<Mutex<HashSet<EndpointId>>>,
    /// The current link to each peer, by a per-process connection number.
    links: Arc<Mutex<HashMap<EndpointId, (u64, Connection)>>>,
    next_link: Arc<std::sync::atomic::AtomicU64>,
}

/// How long the larger-key home waits without a link before dialing itself.
const SECOND_DIALER_WAIT: Duration = Duration::from_secs(3);
/// How often linked homes swap what they have and who they are linked to.
const RESYNC: Duration = Duration::from_secs(5);

pub async fn run(endpoint: Endpoint, cfg: Config, hub: Hub) -> Result<()> {
    let mut direct: HashMap<EndpointId, Vec<SocketAddr>> = HashMap::new();
    for d in &cfg.direct {
        let (k, a) = d.split_once('@').context("direct entries look like <key>@<ip:port>")?;
        direct.entry(EndpointId::from_str(k)?).or_default().push(a.parse()?);
    }
    let net = Net {
        endpoint: endpoint.clone(),
        hub,
        allowed: Arc::new(Mutex::new(HashSet::new())),
        links: Arc::new(Mutex::new(HashMap::new())),
        next_link: Arc::new(std::sync::atomic::AtomicU64::new(1)),
    };

    tokio::spawn(fetch_loop(net.clone()));
    // Fill `allowed` before accepting anyone.
    let first_hosts = net.hub.watch_hosts().borrow().clone();
    *net.allowed.lock().unwrap() = first_hosts.iter().filter_map(|h| key_of(&h.public_key)).collect();
    tokio::spawn(manage_hosts(net.clone(), direct));
    tokio::spawn(join_loop(net.clone()));
    tokio::spawn(cut_watch(net.clone()));

    while let Some(incoming) = endpoint.accept().await {
        let net = net.clone();
        tokio::spawn(async move {
            let conn = match incoming.accept() {
                Ok(a) => match a.await {
                    Ok(c) => c,
                    Err(e) => return tracing::debug!("handshake failed: {e:#}"),
                },
                Err(e) => return tracing::debug!("incoming failed: {e:#}"),
            };
            let peer = conn.remote_id();
            if net.hub.is_cut_peer(&peer) {
                conn.close(5u32.into(), b"cut (test)");
                return;
            }
            if !net.allowed.lock().unwrap().contains(&peer) {
                if let Err(e) = guest(net, conn).await {
                    tracing::info!(%peer, "guest link ended: {e:#}");
                }
                return;
            }
            if let Err(e) = serve(net, conn).await {
                tracing::info!(%peer, "link ended: {e:#}");
            }
        });
    }
    Ok(())
}

/// Test only: while links are cut, close any that exist.
async fn cut_watch(net: Net) {
    loop {
        tokio::time::sleep(Duration::from_millis(200)).await;
        {
            let conns: Vec<Connection> = net.links.lock().unwrap().iter().filter(|(k, _)| net.hub.is_cut_peer(k)).map(|(_, (_, c))| c.clone()).collect();
            for c in conns {
                c.close(5u32.into(), b"cut (test)");
            }
        }
    }
}

fn key_of(b: &[u8]) -> Option<EndpointId> {
    EndpointId::from_bytes(&<[u8; 32]>::try_from(b).ok()?).ok()
}

/// Keep one dial loop per host on the current list; close links to homes taken off it.
async fn manage_hosts(net: Net, direct: HashMap<EndpointId, Vec<SocketAddr>>) {
    let mut rx = net.hub.watch_hosts();
    let mut dials: HashMap<EndpointId, tokio::task::JoinHandle<()>> = HashMap::new();
    let me = net.endpoint.id();
    loop {
        let hosts = rx.borrow_and_update().clone();
        let mut want: HashMap<EndpointId, Vec<SocketAddr>> = HashMap::new();
        for h in &hosts {
            let Some(k) = key_of(&h.public_key) else { continue };
            let mut addrs: Vec<SocketAddr> = h.addrs.iter().filter_map(|a| a.parse().ok()).collect();
            addrs.extend(direct.get(&k).cloned().unwrap_or_default());
            addrs.dedup();
            want.insert(k, addrs);
        }
        *net.allowed.lock().unwrap() = want.keys().copied().collect();
        let gone: Vec<EndpointId> = dials.keys().filter(|k| !want.contains_key(*k)).copied().collect();
        for k in gone {
            tracing::info!(peer = %k, "no longer a host: closing its link");
            if let Some(d) = dials.remove(&k) {
                d.abort();
            }
            if let Some((_, c)) = net.links.lock().unwrap().get(&k) {
                c.close(4u32.into(), b"removed from the host list");
            }
        }
        for (k, addrs) in want {
            if k == me || dials.contains_key(&k) {
                continue;
            }
            let first = me.as_bytes() < k.as_bytes();
            dials.insert(k, tokio::spawn(dial_loop(net.clone(), k, addrs, first)));
        }
        if rx.changed().await.is_err() {
            return;
        }
    }
}

/// A key not on the host list connected. If it shows a valid invite, hold it (sending nothing of
/// the world) until the hosts approve or refuse it; then send the host lists, or say why not.
async fn guest(net: Net, conn: Connection) -> Result<()> {
    let peer = conn.remote_id();
    let hello = tokio::time::timeout(Duration::from_secs(10), async {
        loop {
            let mut r = conn.accept_uni().await?;
            let mut lane = [0u8; 1];
            tokio::io::AsyncReadExt::read_exact(&mut r, &mut lane).await?;
            if lane[0] != 0 {
                continue;
            }
            match frame::read(&mut r).await? {
                Some(Envelope { body: Some(Body::Hello(h)) }) => return anyhow::Ok(h),
                _ => anyhow::bail!("did not start with Hello"),
            }
        }
    })
    .await
    .context("no Hello")??;
    if let Err(why) = net.hub.guest_hello(peer, &hello) {
        tracing::warn!(%peer, home = %hello.home_id, "refused a home not on the host list: {why}");
        conn.close(1u32.into(), why.as_bytes());
        return Ok(());
    }
    tracing::info!(%peer, home = %hello.home_id, "a home waits to join while the hosts vote");
    loop {
        match net.hub.guest_state(peer) {
            crate::hub::GuestState::Approved => {
                let mut s = conn.open_uni().await?;
                s.write_all(&[0]).await?;
                s.write_all(&frame::encode(&net.hub.welcome())).await?;
                s.finish()?;
                tracing::info!(%peer, home = %hello.home_id, "sent the host lists to the home that joined");
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_secs(10)) => {}
                    _ = conn.closed() => {}
                }
                conn.close(0u32.into(), b"welcome");
                return Ok(());
            }
            crate::hub::GuestState::Refused(why) => {
                conn.close(1u32.into(), why.as_bytes());
                return Ok(());
            }
            crate::hub::GuestState::Waiting => {
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_secs(1)) => {}
                    e = conn.closed() => anyhow::bail!("left: {e}"),
                }
            }
        }
    }
}

/// While this home has a join code: ask the hosts in it, one at a time, until one sends the host
/// lists that include this home.
async fn join_loop(net: Net) {
    let mut rx = net.hub.watch_join();
    let mut last_note = String::new();
    loop {
        let code = rx.borrow_and_update().clone();
        if let Some(code) = code {
            match crate::hosts::decode_code(&code) {
                None => net.hub.join_note("The saved join code is not valid; run /dirtblock join again.".into()),
                Some(c) => {
                    for (key, addrs) in &c.hosts {
                        match try_join(&net, *key, addrs, &c.secret).await {
                            Ok(()) => break,
                            Err(e) => {
                                let msg = format!("{e:#}");
                                tracing::info!(peer = %key, "joining: {msg}");
                                // Say why once, if a host refused (not for a home that is just away).
                                // Some answers will not change by asking again: stop and say so.
                                let last = ["expired", "used by another", "already called", "not a host", "home_id of up to"];
                                if msg.contains("refused") && last.iter().any(|w| msg.contains(w)) {
                                    net.hub.join_give_up(format!("Joining stopped: {msg}. Fix that, then run /dirtblock join again (with a new code if the old one is used or expired)."));
                                    break;
                                }
                                if msg.contains("refused") && msg != last_note {
                                    net.hub.join_note(format!("Joining: {msg}"));
                                    last_note = msg;
                                }
                            }
                        }
                        if rx.borrow().is_none() {
                            break;
                        }
                    }
                }
            }
            if rx.borrow().is_some() {
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_secs(10)) => {}
                    r = rx.changed() => if r.is_err() { return },
                }
                continue;
            }
        }
        if rx.changed().await.is_err() {
            return;
        }
    }
}

async fn try_join(net: &Net, key: EndpointId, addrs: &[SocketAddr], secret: &[u8]) -> Result<()> {
    let addr = EndpointAddr::from_parts(key, addrs.iter().copied().map(TransportAddr::Ip));
    let conn = tokio::time::timeout(Duration::from_secs(15), net.endpoint.connect(addr, ALPN)).await.context("no answer")??;
    let mut l0 = conn.open_uni().await?;
    l0.write_all(&[0]).await?;
    let mut l1 = conn.open_uni().await?;
    l1.write_all(&[1]).await?;
    let hello = Hello {
        home_id: net.hub.home_id().to_string(),
        protocol: PROTOCOL,
        invite: secret.to_vec(),
        addrs: net.hub.announce().to_vec(),
    };
    l0.write_all(&frame::encode(&Envelope { body: Some(Body::Hello(hello)) })).await?;
    loop {
        let mut r = tokio::select! {
            r = conn.accept_uni() => r?,
            e = conn.closed() => anyhow::bail!("refused: {e}"),
        };
        let mut lane = [0u8; 1];
        tokio::io::AsyncReadExt::read_exact(&mut r, &mut lane).await?;
        if lane[0] != 0 {
            continue;
        }
        while let Some(env) = frame::read(&mut r).await? {
            if let Some(Body::Welcome(h)) = env.body {
                net.hub.welcomed(key, h).map_err(|e| anyhow::anyhow!("refused the host lists: {e}"))?;
                conn.close(0u32.into(), b"thanks");
                return Ok(());
            }
        }
        anyhow::bail!("the host closed its lane without sending the host lists");
    }
}

async fn dial_loop(net: Net, peer: EndpointId, addrs: Vec<SocketAddr>, first: bool) {
    let mut backoff = Duration::from_secs(1);
    let mut unlinked_since = tokio::time::Instant::now();
    loop {
        let linked = net.links.lock().unwrap().contains_key(&peer);
        if linked {
            unlinked_since = tokio::time::Instant::now();
        }
        if !linked && !net.hub.is_cut_peer(&peer) && (first || unlinked_since.elapsed() >= SECOND_DIALER_WAIT) {
            let addr = EndpointAddr::from_parts(peer, addrs.iter().copied().map(TransportAddr::Ip));
            match net.endpoint.connect(addr, ALPN).await {
                Ok(conn) => {
                    backoff = Duration::from_secs(1);
                    if let Err(e) = serve(net.clone(), conn).await {
                        tracing::info!(%peer, "link ended: {e:#}");
                    }
                    // Give the first dialer its head start again before redialing ourselves.
                    unlinked_since = tokio::time::Instant::now();
                }
                Err(e) => {
                    tracing::debug!(%peer, "connect failed: {e:#}");
                    backoff = (backoff * 2).min(Duration::from_secs(15));
                }
            }
        }
        tokio::time::sleep(backoff).await;
    }
}

/// Run one connection until it closes, replacing any older link to the same peer.
async fn serve(net: Net, conn: Connection) -> Result<()> {
    let peer = conn.remote_id();
    let n = net.next_link.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    if let Some((_, old)) = net.links.lock().unwrap().insert(peer, (n, conn.clone())) {
        tracing::info!(%peer, "a newer link replaces the old one");
        old.close(2u32.into(), b"replaced by a newer link");
    }
    let result = serve_inner(&net, &conn, peer, n).await;
    let mut links = net.links.lock().unwrap();
    if links.get(&peer).is_some_and(|(cur, _)| *cur == n) {
        links.remove(&peer);
    }
    result
}

async fn serve_inner(net: &Net, conn: &Connection, peer: EndpointId, n: u64) -> Result<()> {
    // Our two outgoing lanes. Subscribe before the greeting so nothing slips between.
    let mut rx = net.hub.subscribe();
    let mut reliable = conn.open_uni().await?;
    let mut live = conn.open_uni().await?;
    reliable.write_all(&[0]).await?;
    live.write_all(&[1]).await?;
    let hello = Envelope {
        body: Some(Body::Hello(Hello { home_id: net.hub.home_id().to_string(), protocol: PROTOCOL, addrs: net.hub.announce().to_vec(), ..Default::default() })),
    };
    reliable.write_all(&frame::encode(&hello)).await?;
    let have = Envelope { body: Some(Body::Have(net.hub.have())) };
    reliable.write_all(&frame::encode(&have)).await?;
    for bytes in net.hub.greeting() {
        live.write_all(&bytes).await?;
    }

    // Who the peer is, once its Hello arrives.
    let peer_home: Arc<Mutex<Option<String>>> = Arc::new(Mutex::new(None));
    let writer_home = peer_home.clone();
    let hub = net.hub.clone();
    // The live lane has its own writer, so a reliable write waiting on a slow link never holds up
    // moves, hits and chat. Its queue is short: when full, a frame is dropped rather than late (the
    // next pose replaces it). QUIC sends the live stream first when both have data.
    let _ = live.set_priority(1);
    let (live_tx, mut live_rx) = tokio::sync::mpsc::channel::<Arc<Vec<u8>>>(LIVE_QUEUE);
    let live_writer = async move {
        while let Some(bytes) = live_rx.recv().await {
            live.write_all(&bytes).await?;
        }
        anyhow::Ok(())
    };
    let writer = async move {
        // Changes wait for the peer's catch-up; anything before it is in the catch-up too.
        let mut caught_up = false;
        let mut every = tokio::time::interval(RESYNC);
        every.tick().await;
        loop {
            let got = tokio::select! {
                r = rx.recv() => r,
                _ = every.tick() => {
                    // Now and then: say what we have, so the peer sends anything we missed while
                    // links came and went, and who we are linked to.
                    reliable.write_all(&frame::encode(&Envelope { body: Some(Body::Have(hub.have())) })).await?;
                    hub.send_links();
                    continue;
                }
            };
            let out: Outbound = match got {
                Ok(o) => o,
                Err(RecvError::Lagged(n)) => {
                    // Frames were lost. Reconnecting runs catch-up again, which repairs it.
                    anyhow::bail!("fell {n} frames behind sending to this peer; reconnecting");
                }
                Err(RecvError::Closed) => break,
            };
            match out.to {
                Some(to) if to != peer => continue,
                Some(_) => {
                    // A frame for this peer alone on the reliable lane is its catch-up.
                    if out.lane == Lane::Reliable {
                        caught_up = true;
                    }
                }
                None if out.from == Some(peer) => continue,
                None if out.lane == Lane::Reliable && !caught_up => continue,
                None => {
                    if let Some(origin) = &out.origin {
                        let home = writer_home.lock().unwrap().clone();
                        if home.is_some_and(|h| hub.has_from_source(&h, origin)) {
                            continue;
                        }
                    }
                }
            }
            match out.lane {
                Lane::Reliable => reliable.write_all(&out.bytes).await?,
                Lane::Live => match live_tx.try_send(out.bytes) {
                    Ok(()) => {}
                    Err(tokio::sync::mpsc::error::TrySendError::Full(_)) => {
                        tracing::debug!("live lane full: dropped a frame");
                    }
                    Err(tokio::sync::mpsc::error::TrySendError::Closed(_)) => break,
                },
            }
        }
        anyhow::Ok(())
    };

    // Their two incoming lanes, in either order.
    let reader = |mut recv: iroh::endpoint::RecvStream| {
        let hub = net.hub.clone();
        let peer_home = peer_home.clone();
        async move {
            let mut lane = [0u8; 1];
            tokio::io::AsyncReadExt::read_exact(&mut recv, &mut lane).await?;
            while let Some(env) = frame::read(&mut recv).await? {
                if let Some(Body::Hello(h)) = &env.body {
                    anyhow::ensure!(h.protocol == PROTOCOL, "peer speaks protocol {}", h.protocol);
                    tracing::info!(%peer, home = %h.home_id, "linked to home");
                    *peer_home.lock().unwrap() = Some(h.home_id.clone());
                    hub.linked(peer, h);
                    if !h.invite.is_empty() {
                        // A joined home that missed its welcome: send the host lists again.
                        hub.send_to(peer, &hub.welcome());
                    }
                    continue;
                }
                let home = peer_home.lock().unwrap().clone().unwrap_or_default();
                hub.from_peer(peer, &home, env);
            }
            anyhow::Ok(())
        }
    };
    let a = conn.accept_uni().await?;
    let b = conn.accept_uni().await?;

    // Two-way streams: a peer asking for a plugin file.
    let files = async {
        loop {
            let (send, mut recv) = conn.accept_bi().await?;
            let hub = net.hub.clone();
            tokio::spawn(async move {
                let mut tag = [0u8; 1];
                if tokio::io::AsyncReadExt::read_exact(&mut recv, &mut tag).await.is_err() || tag[0] != crate::files::REQUEST_TAG {
                    return;
                }
                let h2 = hub.clone();
                if let Err(e) = hub.files.serve(send, recv, move |h| h2.shareable(h)).await {
                    tracing::debug!(%peer, "sending a file failed: {e:#}");
                }
            });
        }
        #[allow(unreachable_code)]
        anyhow::Ok(())
    };

    let result = tokio::select! {
        r = writer => r,
        r = live_writer => r,
        r = files => r,
        r = reader(a) => r,
        r = reader(b) => r,
        e = conn.closed() => Err(anyhow::anyhow!("closed: {e}")),
    };
    // A replaced link says nothing about the home: its new link is up.
    let current = net.links.lock().unwrap().get(&peer).is_some_and(|(cur, _)| *cur == n);
    if current {
        if let Some(home) = peer_home.lock().unwrap().clone() {
            net.hub.peer_gone(&home);
        }
    }
    result
}

/// Fetch the plugin files this home lacks, from any linked home. A peer that sends a copy with
/// the wrong hash is passed over for that file, and the next one is asked.
async fn fetch_loop(net: Net) {
    let mut bad: HashMap<crate::plugins::Hash, HashSet<EndpointId>> = HashMap::new();
    let mut turn = 0usize;
    loop {
        tokio::time::sleep(Duration::from_secs(3)).await;
        net.hub.watch_plugins();
        let wanted = net.hub.missing_files();
        if wanted.is_empty() {
            continue;
        }
        let mut links: Vec<(EndpointId, Connection)> =
            net.links.lock().unwrap().iter().map(|(k, (_, c))| (*k, c.clone())).collect();
        if links.is_empty() {
            continue;
        }
        links.sort_by_key(|(k, _)| *k.as_bytes());
        turn = turn.wrapping_add(1);
        let n = links.len();
        links.rotate_left(turn % n);
        for (h, max) in wanted {
            let skip = bad.entry(h).or_default();
            if links.iter().all(|(k, _)| skip.contains(k)) {
                skip.clear(); // every home sent a bad copy: start over rather than give up
            }
            for (peer, conn) in &links {
                if skip.contains(peer) {
                    continue;
                }
                let short = crate::plugins::short(&h);
                match net.hub.files.fetch(conn, &h, max).await {
                    Ok(true) => {
                        tracing::info!(%peer, file = %short, "fetched a plugin file");
                        bad.remove(&h);
                        break;
                    }
                    Ok(false) => continue,
                    Err(e) => {
                        let msg = format!("{e:#}");
                        tracing::warn!(%peer, file = %short, "fetching a plugin file failed: {msg}");
                        if msg.contains("mismatch") || msg.contains("larger") {
                            skip.insert(*peer);
                            net.hub.file_note(format!("A home sent an altered copy of plugin file {short}; it was deleted and another home will be asked."));
                        }
                        // A dropped transfer resumes from the same peer next time round.
                        break;
                    }
                }
            }
        }
    }
}

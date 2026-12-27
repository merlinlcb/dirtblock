//! Links between homes over iroh.
//!
//! Each side of a connection opens two one-way streams: lane 0 for reliable frames (it starts
//! with a Hello), lane 1 for live frames. Only keys on the host list may connect.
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

pub const ALPN: &[u8] = b"dirtblock/1";
pub const PROTOCOL: u32 = 1;

pub async fn bind(key: SecretKey, cfg: &Config) -> Result<Endpoint> {
    let builder = if cfg.use_relays {
        Endpoint::builder(presets::N0)
    } else {
        Endpoint::builder(presets::Minimal)
    };
    let builder = builder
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
    allowed: Arc<HashSet<EndpointId>>,
    /// The current link to each peer, by a per-process connection number.
    links: Arc<Mutex<HashMap<EndpointId, (u64, Connection)>>>,
    next_link: Arc<std::sync::atomic::AtomicU64>,
}

/// How long the larger-key home waits without a link before dialing itself.
const SECOND_DIALER_WAIT: Duration = Duration::from_secs(3);
/// How often linked homes swap what they have and who they are linked to.
const RESYNC: Duration = Duration::from_secs(5);

pub async fn run(endpoint: Endpoint, cfg: Config, hub: Hub) -> Result<()> {
    let mut allowed = HashSet::new();
    for p in &cfg.peers {
        allowed.insert(EndpointId::from_str(p.trim()).with_context(|| format!("bad peer key {p:?}"))?);
    }
    let mut direct: HashMap<EndpointId, Vec<SocketAddr>> = HashMap::new();
    for d in &cfg.direct {
        let (k, a) = d.split_once('@').context("direct entries look like <key>@<ip:port>")?;
        direct.entry(EndpointId::from_str(k)?).or_default().push(a.parse()?);
    }
    let net = Net {
        endpoint: endpoint.clone(),
        hub,
        allowed: Arc::new(allowed),
        links: Arc::new(Mutex::new(HashMap::new())),
        next_link: Arc::new(std::sync::atomic::AtomicU64::new(1)),
    };

    tokio::spawn(fetch_loop(net.clone()));
    let me = endpoint.id();
    for peer in net.allowed.iter().copied() {
        let first = me.as_bytes() < peer.as_bytes();
        let addrs = direct.get(&peer).cloned().unwrap_or_default();
        tokio::spawn(dial_loop(net.clone(), peer, addrs, first));
    }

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
            if !net.allowed.contains(&peer) {
                tracing::warn!(%peer, "refused a key that is not on the host list");
                conn.close(1u32.into(), b"not on host list");
                return;
            }
            if let Err(e) = serve(net, conn).await {
                tracing::info!(%peer, "link ended: {e:#}");
            }
        });
    }
    Ok(())
}

async fn dial_loop(net: Net, peer: EndpointId, addrs: Vec<SocketAddr>, first: bool) {
    let mut backoff = Duration::from_secs(1);
    let mut unlinked_since = tokio::time::Instant::now();
    loop {
        let linked = net.links.lock().unwrap().contains_key(&peer);
        if linked {
            unlinked_since = tokio::time::Instant::now();
        }
        if !linked && (first || unlinked_since.elapsed() >= SECOND_DIALER_WAIT) {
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
        body: Some(Body::Hello(Hello { home_id: net.hub.home_id().to_string(), protocol: PROTOCOL })),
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
                Some(_) => caught_up = true,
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
            let stream = match out.lane {
                Lane::Reliable => &mut reliable,
                Lane::Live => &mut live,
            };
            stream.write_all(&out.bytes).await?;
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
                    hub.linked(&h.home_id);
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

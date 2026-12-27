//! Links between homes over iroh.
//!
//! Each side of a connection opens two one-way streams: lane 0 for reliable frames (it starts
//! with a Hello), lane 1 for live frames. Only keys on the host list may connect. To avoid two
//! connections per pair, the home with the smaller key dials and the other waits.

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
    connected: Arc<Mutex<HashSet<EndpointId>>>,
}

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
        connected: Arc::new(Mutex::new(HashSet::new())),
    };

    let me = endpoint.id();
    for peer in net.allowed.iter().copied() {
        if me.as_bytes() < peer.as_bytes() {
            let addrs = direct.get(&peer).cloned().unwrap_or_default();
            tokio::spawn(dial_loop(net.clone(), peer, addrs));
        }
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

async fn dial_loop(net: Net, peer: EndpointId, addrs: Vec<SocketAddr>) {
    let mut backoff = Duration::from_secs(1);
    loop {
        if !net.connected.lock().unwrap().contains(&peer) {
            let addr = EndpointAddr::from_parts(peer, addrs.iter().copied().map(TransportAddr::Ip));
            match net.endpoint.connect(addr, ALPN).await {
                Ok(conn) => {
                    backoff = Duration::from_secs(1);
                    if let Err(e) = serve(net.clone(), conn).await {
                        tracing::info!(%peer, "link ended: {e:#}");
                    }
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

/// Run one connection until it closes.
async fn serve(net: Net, conn: Connection) -> Result<()> {
    let peer = conn.remote_id();
    net.connected.lock().unwrap().insert(peer);
    let result = serve_inner(&net, &conn, peer).await;
    net.connected.lock().unwrap().remove(&peer);
    result
}

async fn serve_inner(net: &Net, conn: &Connection, peer: EndpointId) -> Result<()> {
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
    for bytes in net.hub.greeting() {
        live.write_all(&bytes).await?;
    }

    let writer = async move {
        loop {
            let out: Outbound = match rx.recv().await {
                Ok(o) => o,
                Err(RecvError::Lagged(n)) => {
                    // Stage 2's catch-up repairs this; for now make it loud.
                    tracing::warn!(%peer, dropped = n, "fell behind sending to a peer");
                    continue;
                }
                Err(RecvError::Closed) => break,
            };
            if out.from == Some(peer) {
                continue;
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
    let peer_home: Arc<Mutex<Option<String>>> = Arc::new(Mutex::new(None));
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

    let result = tokio::select! {
        r = writer => r,
        r = reader(a) => r,
        r = reader(b) => r,
        e = conn.closed() => Err(anyhow::anyhow!("closed: {e}")),
    };
    if let Some(home) = peer_home.lock().unwrap().clone() {
        net.hub.peer_gone(&home);
    }
    result
}

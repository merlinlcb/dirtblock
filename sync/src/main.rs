//! Dirtblock sync service: runs beside one home's Paper server, outside its process.
//!
//! - The game server connects to it over a local TCP socket (`local_port`).
//! - It connects to the other homes over iroh, by public key.
//! - Changes are stamped here, saved to a log, and passed along to every other home.
//! - A home or game server that was away is sent what it missed from the log (`Have`).
//! - Live frames (poses, actions, presence) go to direct peers only and are never saved.

mod compact;
mod config;
mod files;
mod frame;
mod hlc;
mod hosts;
mod hub;
mod install;
mod local;
mod land;
mod maint;
mod peers;
mod plugins;
mod snapshot;
mod store;

#[allow(dead_code)]
pub mod pb {
    include!(concat!(env!("OUT_DIR"), "/dirtblock.v1.rs"));
}

use anyhow::{Context, Result};
use std::path::PathBuf;

#[tokio::main]
async fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "info,iroh=warn,noq=warn".into()),
        )
        .with_writer(std::io::stderr)
        .init();

    let mut args = std::env::args().skip(1);
    let cmd = args.next().unwrap_or_else(|| "run".into());
    let cfg_path = PathBuf::from(args.next().unwrap_or_else(|| "dirtblock-sync.toml".into()));

    match cmd.as_str() {
        // Print this home's permanent address (its public key), creating the key on first use.
        "id" => {
            let cfg = config::Config::load(&cfg_path)?;
            let key = config::load_or_create_key(&cfg.data_dir)?;
            println!("{}", key.public());
            Ok(())
        }
        // Print what the change log holds, per home: the highest seq with none missing below it.
        // For tests and checks; run it only while the service is stopped.
        "have" => {
            let cfg = config::Config::load(&cfg_path)?;
            let store = store::Store::open(&cfg.data_dir)?;
            let mut have: Vec<_> = store.have().into_iter().collect();
            have.sort();
            for (home, seq) in have {
                println!("{home} {seq}");
            }
            Ok(())
        }
        "blocks" => {
            // The block state the change log settles to (newest stamp wins per block), as a count
            // and a digest: homes that hold the same world print the same line.
            use sha2::Digest;
            let cfg = config::Config::load(&cfg_path)?;
            let mut store = store::Store::open(&cfg.data_dir)?;
            let mut last: std::collections::BTreeMap<(String, i32, i32, i32), (pb::Stamp, String)> = Default::default();
            for c in store.missing(&Default::default(), None, None)? {
                let (Some(st), Some(pb::change::Body::Block(b))) = (c.stamp, c.body) else { continue };
                let k = (b.dimension.clone(), b.x, b.y, b.z);
                if last.get(&k).is_none_or(|(s, _)| hlc::cmp(s, &st) == std::cmp::Ordering::Less) {
                    last.insert(k, (st, b.new_state));
                }
            }
            let mut h = sha2::Sha256::new();
            for ((d, x, y, z), (_, state)) in &last {
                h.update(format!("{d} {x} {y} {z} {state}\n").as_bytes());
            }
            let hex: String = h.finalize().iter().take(8).map(|b| format!("{b:02x}")).collect();
            println!("blocks={} digest={hex}", last.len());
            Ok(())
        }
        "run" => {
            let cfg = config::Config::load(&cfg_path)
                .with_context(|| format!("loading {}", cfg_path.display()))?;
            run(cfg).await
        }
        other => anyhow::bail!("unknown command {other:?}; use `run [config]`, `id [config]`, `have [config]` or `blocks [config]`"),
    }
}

async fn run(cfg: config::Config) -> Result<()> {
    if cfg.test_hooks && cfg.clock_offset_ms != 0 {
        hlc::set_test_offset(cfg.clock_offset_ms);
        tracing::warn!(offset_ms = cfg.clock_offset_ms, "test: this home's clock is shifted");
    }
    let key = config::load_or_create_key(&cfg.data_dir)?;
    let store = store::Store::open(&cfg.data_dir)?;
    let book = match hosts::load(&cfg.data_dir)? {
        Some(history) => hosts::HostBook::from_history(history),
        None => {
            // The first host list: this home and the peers in its config.
            let mut direct: std::collections::HashMap<String, Vec<String>> = Default::default();
            for d in &cfg.direct {
                if let Some((k, a)) = d.split_once('@') {
                    direct.entry(k.trim().to_string()).or_default().push(a.trim().to_string());
                }
            }
            let mut list = vec![pb::Host { home_id: cfg.home_id.clone(), public_key: key.public().as_bytes().to_vec(), addrs: cfg.announce.clone() }];
            for p in &cfg.peers {
                let k: iroh::PublicKey = p.trim().parse().with_context(|| format!("bad peer key {p:?}"))?;
                if k != key.public() && !list.iter().any(|h| h.public_key == k.as_bytes()) {
                    list.push(pb::Host { home_id: String::new(), public_key: k.as_bytes().to_vec(), addrs: direct.get(p.trim()).cloned().unwrap_or_default() });
                }
            }
            let book = hosts::HostBook::genesis(list);
            hosts::save(&cfg.data_dir, book.history())?;
            book
        }
    };
    let files = std::sync::Arc::new(files::Files::open(&cfg.data_dir)?);
    let source = {
        let files = files.clone();
        let propose = cfg.game_dir.as_ref().map(|g| g.join("plugins").join("Dirtblock").join("propose"));
        Box::new(move |i: &install::Inst| {
            let mut h = [0u8; 32];
            for (k, b) in h.iter_mut().enumerate() {
                *b = u8::from_str_radix(i.sha.get(k * 2..k * 2 + 2)?, 16).ok()?;
            }
            let jar = install::find_by_hash(&files, propose.as_deref(), &h)?;
            let config = (i.config_sha.len() == 64).then(|| files.dir_path(&i.config_sha));
            Some((jar, config))
        }) as install::Source
    };
    let mut installer = install::Installer::open(
        &cfg.data_dir,
        cfg.game_dir.clone(),
        cfg.skip_plugins.clone(),
        std::time::Duration::from_secs(cfg.startup_timeout_secs),
        source,
    );
    installer.verify_current();
    let hub = hub::Hub::new(cfg.home_id.clone(), store, key.clone(), book, files, installer, cfg.data_dir.clone(), cfg.announce.clone());
    let endpoint = peers::bind(key, &cfg).await?;
    tracing::info!(home = %cfg.home_id, id = %endpoint.id(), port = cfg.local_port, "sync service up");

    if cfg.test_hooks {
        hub.enable_test_hooks();
    }
    tokio::spawn(maint::run(hub.clone(), std::time::Duration::from_secs(cfg.pause_after_secs), cfg.internet_check.clone()));
    {
        // Tell the other homes what this one holds now and then, trim the log once a day, and keep a
        // recent world copy for joining homes.
        let hub = hub.clone();
        let (report, every) = (cfg.have_report_secs.max(1), cfg.compact_every_hours * 3600);
        let snap_ms = cfg.snapshot_every_hours as i64 * 3600 * 1000;
        tokio::spawn(async move {
            let started = std::time::Instant::now();
            let mut last = 0u64;
            loop {
                tokio::time::sleep(std::time::Duration::from_secs(report)).await;
                hub.report_have();
                if snap_ms > 0 {
                    hub.maybe_snapshot(snap_ms);
                }
                let up = started.elapsed().as_secs();
                if every > 0 && up - last >= every {
                    last = up;
                    let hub = hub.clone();
                    let lines = tokio::task::spawn_blocking(move || hub.compact()).await.unwrap_or_default();
                    for l in lines {
                        tracing::info!("{l}");
                    }
                }
            }
        });
    }
    let local = tokio::spawn(local::serve(cfg.local_port, hub.clone()));
    let net = tokio::spawn(peers::run(endpoint.clone(), cfg.clone(), hub.clone()));

    tokio::select! {
        r = local => r??,
        r = net => r??,
        _ = stop_signal() => {
            tracing::info!("shutting down");
            hub.say_goodbye();
            tokio::time::sleep(std::time::Duration::from_millis(300)).await;
            // Closing waits for peers to acknowledge; don't let a slow one hold the change log.
            let _ = tokio::time::timeout(std::time::Duration::from_secs(1), endpoint.close()).await;
            tracing::info!("stopped");
            // Every change is already written; leave now rather than wait on tasks still running.
            std::process::exit(0);
        }
    }
    Ok(())
}

/// Ctrl-C, or (on Linux and macOS) the TERM a service manager sends.
async fn stop_signal() {
    #[cfg(unix)]
    {
        match tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()) {
            Ok(mut term) => {
                tokio::select! { _ = tokio::signal::ctrl_c() => {}, _ = term.recv() => {} }
            }
            Err(_) => {
                let _ = tokio::signal::ctrl_c().await;
            }
        }
    }
    #[cfg(not(unix))]
    {
        let _ = tokio::signal::ctrl_c().await;
    }
}

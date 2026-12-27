//! Dirtblock sync service: runs beside one home's Paper server, outside its process.
//!
//! - The game server connects to it over a local TCP socket (`local_port`).
//! - It connects to the other homes over iroh, by public key.
//! - Changes are stamped here, saved to a log, and passed along to every other home.
//! - A home or game server that was away is sent what it missed from the log (`Have`).
//! - Live frames (poses, actions, presence) go to direct peers only and are never saved.

mod config;
mod frame;
mod hlc;
mod hub;
mod local;
mod peers;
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
        "run" => {
            let cfg = config::Config::load(&cfg_path)
                .with_context(|| format!("loading {}", cfg_path.display()))?;
            run(cfg).await
        }
        other => anyhow::bail!("unknown command {other:?}; use `run [config]` or `id [config]`"),
    }
}

async fn run(cfg: config::Config) -> Result<()> {
    let key = config::load_or_create_key(&cfg.data_dir)?;
    let store = store::Store::open(&cfg.data_dir)?;
    let hub = hub::Hub::new(cfg.home_id.clone(), store);
    let endpoint = peers::bind(key, &cfg).await?;
    tracing::info!(home = %cfg.home_id, id = %endpoint.id(), port = cfg.local_port, "sync service up");

    let local = tokio::spawn(local::serve(cfg.local_port, hub.clone()));
    let net = tokio::spawn(peers::run(endpoint.clone(), cfg.clone(), hub.clone()));

    tokio::select! {
        r = local => r??,
        r = net => r??,
        _ = tokio::signal::ctrl_c() => {
            tracing::info!("shutting down");
            hub.say_goodbye();
            tokio::time::sleep(std::time::Duration::from_millis(300)).await;
            endpoint.close().await;
        }
    }
    Ok(())
}

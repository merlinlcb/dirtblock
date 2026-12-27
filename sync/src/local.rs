//! The link to this home's own game server: 127.0.0.1 only, one connection at a time.

use crate::{frame, hub::Hub};
use anyhow::Result;
use tokio::io::AsyncWriteExt;
use tokio::net::TcpListener;
use tokio::sync::mpsc;

pub async fn serve(port: u16, hub: Hub, bound: tokio::sync::oneshot::Sender<()>) -> Result<()> {
    let mut tries = 0;
    let listener = loop {
        match TcpListener::bind(("127.0.0.1", port)).await {
            Ok(l) => break l,
            // after an update the program before this one may still hold the port for a moment
            Err(e) if e.kind() == std::io::ErrorKind::AddrInUse && tries < 20 => {
                tries += 1;
                tokio::time::sleep(std::time::Duration::from_millis(500)).await;
            }
            Err(e) => return Err(e.into()),
        }
    };
    let _ = bound.send(());
    loop {
        let (sock, addr) = listener.accept().await?;
        sock.set_nodelay(true)?;
        tracing::info!(%addr, "game server connected");
        let (mut rd, mut wr) = sock.into_split();
        let (tx, mut rx) = mpsc::unbounded_channel::<std::sync::Arc<Vec<u8>>>();
        hub.attach_game(tx);

        let writer = tokio::spawn(async move {
            while let Some(bytes) = rx.recv().await {
                if wr.write_all(&bytes).await.is_err() {
                    break;
                }
            }
        });
        // One game server at a time: serve this one until it goes away.
        loop {
            match frame::read(&mut rd).await {
                Ok(Some(env)) => hub.from_game(env),
                Ok(None) => break,
                Err(e) => {
                    tracing::warn!("bad frame from game server: {e:#}");
                    break;
                }
            }
        }
        writer.abort();
        hub.detach_game();
        tracing::info!("game server disconnected");
    }
}

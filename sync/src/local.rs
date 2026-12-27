//! The link to this home's own game server: 127.0.0.1 only, one connection at a time.

use crate::{frame, hub::Hub};
use anyhow::Result;
use tokio::io::AsyncWriteExt;
use tokio::net::TcpListener;
use tokio::sync::mpsc;

pub async fn serve(port: u16, hub: Hub) -> Result<()> {
    let listener = TcpListener::bind(("127.0.0.1", port)).await?;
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

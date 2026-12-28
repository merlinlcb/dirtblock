//! Test stand-in for a Paper server: connects to a sync service, can send one chat change,
//! and prints every frame it receives for a few seconds.
//! Usage: fakegame PORT [TEXT|-] [SECONDS]. With TEXT it also shows a player "Tester" standing
//! at 1.5 -50 -3; "-" or "" only listens.
use prost::Message;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};

#[allow(dead_code)]
mod pb {
    include!(concat!(env!("OUT_DIR"), "/dirtblock.v1.rs"));
}
use pb::{envelope::Body, Envelope};

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    let mut a = std::env::args().skip(1);
    let port: u16 = a.next().unwrap().parse()?;
    let say = a.next();
    let secs: u64 = a.next().map(|s| s.parse().unwrap()).unwrap_or(4);
    let mut s = tokio::net::TcpStream::connect(("127.0.0.1", port)).await?;
    let send = |env: Envelope| {
        let b = env.encode_to_vec();
        let mut out = (b.len() as u32).to_be_bytes().to_vec();
        out.extend(b);
        out
    };
    // Holds nothing, so the sync service replays every change it has from other homes.
    s.write_all(&send(Envelope { body: Some(Body::Have(pb::Have::default())) })).await?;
    tokio::time::sleep(Duration::from_millis(300)).await;
    if let Some(text) = say.filter(|t| !t.is_empty() && t != "-") {
        let pid = vec![1u8; 16];
        s.write_all(&send(Envelope { body: Some(Body::Presence(pb::PlayerPresence {
            player_id: pid.clone(), name: "Tester".into(), online: true, ..Default::default() })) })).await?;
        s.write_all(&send(Envelope { body: Some(Body::Change(pb::Change {
            player_id: pid.clone(),
            body: Some(pb::change::Body::Chat(pb::ChatMessage { text, player_name: "Tester".into(), ..Default::default() })),
            ..Default::default() })) })).await?;
        s.write_all(&send(Envelope { body: Some(Body::Pose(pb::PlayerPose {
            player_id: pid, dimension: "minecraft:overworld".into(), x: 1.5, y: -50.0, z: -3.0,
            pose: "STANDING".into(), ..Default::default() })) })).await?;
    }
    let deadline = tokio::time::Instant::now() + Duration::from_secs(secs);
    loop {
        let mut len = [0u8; 4];
        let r = tokio::time::timeout_at(deadline, s.read_exact(&mut len)).await;
        let Ok(r) = r else { break };
        r?;
        let mut buf = vec![0u8; u32::from_be_bytes(len) as usize];
        s.read_exact(&mut buf).await?;
        println!("RECV {:?}", Envelope::decode(buf.as_slice())?.body);
    }
    Ok(())
}

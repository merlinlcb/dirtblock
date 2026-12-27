//! Test stand-in for a whole home with one busy player: connects to a sync service as its game
//! server, walks a player around and builds (block changes at a steady rate), and counts what
//! arrives from the other homes. Used to grow a test group past the homes that run real servers.
//!
//! Usage: simhome PORT NAME INDEX SECONDS [CHANGES_PER_SECOND]
//! Every 5 s it prints a STAT line; at the end a FINAL line:
//!   own = how long its own changes took to be saved by its sync service (ms, p50/p95/max)
//!   lat = how long other homes' changes took to arrive, from their stamp (ms, p50/p95/max)
//!   from = changes received per home (after the catch-up)
use prost::Message;
use std::collections::{BTreeMap, VecDeque};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

#[allow(dead_code)]
mod pb {
    include!(concat!(env!("OUT_DIR"), "/dirtblock.v1.rs"));
}
use pb::{envelope::Body, Envelope};

fn now_ms() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_millis() as i64
}

fn frame(env: &Envelope) -> Vec<u8> {
    let b = env.encode_to_vec();
    let mut out = (b.len() as u32).to_be_bytes().to_vec();
    out.extend(b);
    out
}

#[derive(Default)]
struct Stats {
    lat: Vec<i64>,
    own: Vec<i64>,
    from: BTreeMap<String, u64>,
    backlog: u64,
}

fn pct(v: &mut [i64]) -> String {
    if v.is_empty() {
        return "-".into();
    }
    v.sort_unstable();
    let at = |p: f64| v[((v.len() - 1) as f64 * p) as usize];
    format!("{}/{}/{}", at(0.5), at(0.95), v[v.len() - 1])
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    let mut a = std::env::args().skip(1);
    let port: u16 = a.next().expect("PORT").parse()?;
    let name = a.next().expect("NAME");
    let idx: i32 = a.next().expect("INDEX").parse()?;
    let secs: u64 = a.next().expect("SECONDS").parse()?;
    let rate: f64 = a.next().map(|s| s.parse().unwrap()).unwrap_or(2.0);

    // The sync service may still be starting.
    let stream = loop {
        match tokio::net::TcpStream::connect(("127.0.0.1", port)).await {
            Ok(s) => break s,
            Err(_) => tokio::time::sleep(Duration::from_millis(200)).await,
        }
    };
    stream.set_nodelay(true)?;
    let (mut rd, mut wr) = stream.into_split();
    let started = now_ms();

    let mut pid = vec![0u8; 16];
    pid[0] = 0x51;
    pid[1..1 + name.len().min(15)].copy_from_slice(&name.as_bytes()[..name.len().min(15)]);
    let player = format!("Sim_{name}");
    wr.write_all(&frame(&Envelope { body: Some(Body::Have(pb::Have::default())) })).await?;
    wr.write_all(&frame(&Envelope { body: Some(Body::Presence(pb::PlayerPresence {
        player_id: pid.clone(), name: player.clone(), online: true, ..Default::default() })) })).await?;

    let stats = std::sync::Arc::new(std::sync::Mutex::new(Stats::default()));
    let sent_at: std::sync::Arc<std::sync::Mutex<VecDeque<Instant>>> = Default::default();

    // Reader: acks for our own changes, and everything other homes send.
    let reader = {
        let stats = stats.clone();
        let sent_at = sent_at.clone();
        tokio::spawn(async move {
            loop {
                let mut len = [0u8; 4];
                if rd.read_exact(&mut len).await.is_err() {
                    break;
                }
                let mut buf = vec![0u8; u32::from_be_bytes(len) as usize];
                if rd.read_exact(&mut buf).await.is_err() {
                    break;
                }
                let Ok(env) = Envelope::decode(buf.as_slice()) else { continue };
                let mut st = stats.lock().unwrap();
                match env.body {
                    Some(Body::Ack(_)) => {
                        if let Some(t) = sent_at.lock().unwrap().pop_front() {
                            st.own.push(t.elapsed().as_millis() as i64);
                        }
                    }
                    Some(Body::Change(c)) => {
                        let Some(s) = c.stamp else { continue };
                        if s.time_ms < started {
                            st.backlog += 1;
                        } else {
                            st.lat.push(now_ms() - s.time_ms);
                            *st.from.entry(s.home_id).or_default() += 1;
                        }
                    }
                    _ => {}
                }
            }
        })
    };

    let end = Instant::now() + Duration::from_secs(secs);
    let mut pose_every = tokio::time::interval(Duration::from_millis(100));
    let mut build_every = tokio::time::interval(Duration::from_secs_f64(1.0 / rate));
    let mut stat_every = tokio::time::interval(Duration::from_secs(5));
    stat_every.tick().await;
    let (bx, bz) = (-40 + idx * 3, 40);
    let mut k: i32 = 0;
    let mut t: u64 = 0;
    let mut sent = 0u64;
    let report = |label: &str, sent: u64| {
        let mut st = stats.lock().unwrap();
        let from: Vec<String> = st.from.iter().map(|(h, n)| format!("{h}={n}")).collect();
        let (mut lat, mut own) = (std::mem::take(&mut st.lat), std::mem::take(&mut st.own));
        println!("{label} {name} sent={sent} recv={} backlog={} own={} lat={} from={}",
            st.from.values().sum::<u64>(), st.backlog, pct(&mut own), pct(&mut lat), from.join(","));
        if label == "STAT" {
            // Keep the full run's numbers for FINAL.
            st.lat = lat;
            st.own = own;
        }
    };
    while Instant::now() < end {
        tokio::select! {
            _ = pose_every.tick() => {
                t += 1;
                let ang = t as f64 / 40.0;
                let pose = pb::PlayerPose {
                    player_id: pid.clone(), dimension: "minecraft:overworld".into(),
                    x: bx as f64 + 1.5 + ang.cos() * 3.0, y: -60.0, z: bz as f64 - 4.0 + ang.sin() * 3.0,
                    yaw: (ang * 57.3) as f32 % 360.0, pose: "STANDING".into(), tick: t, ..Default::default()
                };
                wr.write_all(&frame(&Envelope { body: Some(Body::Pose(pose)) })).await?;
            }
            _ = build_every.tick() => {
                // Fill a 3x10 wall with stone, then clear it, over and over.
                let (x, y) = (bx + k % 3, -60 + (k / 3) % 10);
                let fill = (k / 30) % 2 == 0;
                let (old, new) = if fill { ("minecraft:air", "minecraft:stone") } else { ("minecraft:stone", "minecraft:air") };
                k += 1;
                let c = pb::Change {
                    player_id: pid.clone(),
                    body: Some(pb::change::Body::Block(pb::BlockChange {
                        dimension: "minecraft:overworld".into(), x, y, z: bz,
                        old_state: old.into(), new_state: new.into(), placed: fill, ..Default::default()
                    })),
                    ..Default::default()
                };
                sent_at.lock().unwrap().push_back(Instant::now());
                wr.write_all(&frame(&Envelope { body: Some(Body::Change(c)) })).await?;
                sent += 1;
            }
            _ = stat_every.tick() => report("STAT", sent),
        }
    }
    wr.write_all(&frame(&Envelope { body: Some(Body::Presence(pb::PlayerPresence {
        player_id: pid, name: player, online: false, ..Default::default() })) })).await?;
    tokio::time::sleep(Duration::from_millis(500)).await;
    reader.abort();
    report("FINAL", sent);
    Ok(())
}

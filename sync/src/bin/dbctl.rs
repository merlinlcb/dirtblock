//! Test and admin stand-in for a game server's commands: connects to a sync service as its game
//! server, sends one request (as `/dirtblock <kind> ...` would), and prints what comes back.
//!
//! Usage: dbctl PORT KIND [ARG] [yes|no] [as PLAYER_UUID_HEX NAME] [wait SECONDS]
//!   KIND: invite, join, unhost, hosts, vote, plugins, or watch (send nothing, just listen)
//! Prints "R <line>" for answers to this request and "N <line>" for notices to all ops.
//! While connected it replaces the home's game server link, so use it on homes without one.

use prost::Message;
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

#[allow(dead_code)]
mod pb {
    include!(concat!(env!("OUT_DIR"), "/dirtblock.v1.rs"));
}
use pb::{envelope::Body, Envelope, PluginRequest};

fn frame(env: &Envelope) -> Vec<u8> {
    let b = env.encode_to_vec();
    let mut out = (b.len() as u32).to_be_bytes().to_vec();
    out.extend(b);
    out
}

fn unhex(s: &str) -> Vec<u8> {
    let s: String = s.chars().filter(|c| c.is_ascii_hexdigit()).collect();
    (0..s.len() / 2).map(|i| u8::from_str_radix(&s[i * 2..i * 2 + 2], 16).unwrap()).collect()
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    anyhow::ensure!(args.len() >= 2, "usage: dbctl PORT KIND [ARG] [yes|no] [as UUID NAME] [wait SECONDS]");
    let port: u16 = args[0].parse()?;
    let kind = args[1].clone();
    let mut r = PluginRequest { kind: kind.clone(), request_id: 1, ..Default::default() };
    let mut wait = 3.0f64;
    let mut i = 2;
    while i < args.len() {
        match args[i].as_str() {
            "yes" => r.flag = true,
            "no" => r.flag = false,
            "as" if i + 2 < args.len() => {
                r.player_uuid = unhex(&args[i + 1]);
                r.player_name = args[i + 2].clone();
                i += 2;
            }
            "wait" if i + 1 < args.len() => {
                wait = args[i + 1].parse()?;
                i += 1;
            }
            other => r.arg = other.to_string(),
        }
        i += 1;
    }

    let mut sock = tokio::net::TcpStream::connect(("127.0.0.1", port)).await?;
    if kind != "watch" {
        sock.write_all(&frame(&Envelope { body: Some(Body::Request(r)) })).await?;
    }
    let end = Instant::now() + Duration::from_secs_f64(wait);
    let mut buf = Vec::new();
    let mut chunk = [0u8; 65536];
    loop {
        let left = end.saturating_duration_since(Instant::now());
        if left.is_zero() {
            break;
        }
        let n = match tokio::time::timeout(left, sock.read(&mut chunk)).await {
            Ok(Ok(0)) | Err(_) => break,
            Ok(Ok(n)) => n,
            Ok(Err(e)) => return Err(e.into()),
        };
        buf.extend_from_slice(&chunk[..n]);
        while buf.len() >= 4 {
            let len = u32::from_be_bytes(buf[..4].try_into().unwrap()) as usize;
            if buf.len() < 4 + len {
                break;
            }
            let env = Envelope::decode(&buf[4..4 + len])?;
            buf.drain(..4 + len);
            if let Some(Body::Notice(n)) = env.body {
                let tag = if n.request_id == 0 { "N" } else { "R" };
                for l in n.lines {
                    println!("{tag} {l}");
                }
            }
        }
    }
    Ok(())
}

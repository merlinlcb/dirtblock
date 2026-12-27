//! Length-prefixed protobuf frames: 4-byte big-endian length, then an encoded Envelope.

use crate::pb::Envelope;
use anyhow::{Result, bail};
use prost::Message;
use tokio::io::{AsyncRead, AsyncReadExt};

pub const MAX_FRAME: usize = 4 * 1024 * 1024;

pub async fn read<R: AsyncRead + Unpin>(r: &mut R) -> Result<Option<Envelope>> {
    let mut len = [0u8; 4];
    match r.read_exact(&mut len).await {
        Ok(_) => {}
        Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => return Ok(None),
        Err(e) => return Err(e.into()),
    }
    let len = u32::from_be_bytes(len) as usize;
    if len > MAX_FRAME {
        bail!("frame of {len} bytes is over the limit");
    }
    let mut buf = vec![0u8; len];
    r.read_exact(&mut buf).await?;
    Ok(Some(Envelope::decode(buf.as_slice())?))
}

pub fn encode(env: &Envelope) -> Vec<u8> {
    let body = env.encode_to_vec();
    let mut out = Vec::with_capacity(4 + body.len());
    out.extend_from_slice(&(body.len() as u32).to_be_bytes());
    out.extend_from_slice(&body);
    out
}

//! Plugin files, stored by SHA-256 and fetched from other homes.
//!
//! - A file lives at `files/<hex>` once its hash has been checked; a download in progress is
//!   `files/<hex>.part` and picks up where it stopped.
//! - Asking a peer: open a two-way stream, send `F` then a length-prefixed `FileRequest`. The peer
//!   answers with 8 bytes (how many bytes follow, or all ones if it will not send it) then the bytes.
//! - A peer only sends files that a proposal shares (not no-share plugins).
//! - A finished download whose hash is wrong is deleted, and the next peer is asked.

use crate::pb::FileRequest;
use crate::plugins::{hex, Hash};
use anyhow::{bail, Context, Result};
use prost::Message;
use sha2::{Digest, Sha256};
use std::io::Read;
use std::path::{Path, PathBuf};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

pub const REQUEST_TAG: u8 = b'F';
const NOT_HERE: u64 = u64::MAX;
const MAX_FILE: u64 = 16 * 1024 * 1024 * 1024; // World copies are big

pub struct Files {
    dir: PathBuf,
}

pub fn hash_file(path: &Path) -> Result<(Hash, u64)> {
    let mut f = std::fs::File::open(path).with_context(|| format!("opening {}", path.display()))?;
    let mut h = Sha256::new();
    let mut buf = vec![0u8; 64 * 1024];
    let mut n = 0u64;
    loop {
        let r = f.read(&mut buf)?;
        if r == 0 {
            break;
        }
        h.update(&buf[..r]);
        n += r as u64;
    }
    Ok((h.finalize().into(), n))
}

impl Files {
    pub fn open(dir: &Path) -> Result<Self> {
        let dir = dir.join("files");
        std::fs::create_dir_all(&dir)?;
        Ok(Self { dir })
    }

    pub fn path(&self, h: &Hash) -> PathBuf {
        self.dir.join(hex(h))
    }

    /// A stored file by its hex name.
    pub fn dir_path(&self, hex: &str) -> PathBuf {
        self.dir.join(hex)
    }

    fn part(&self, h: &Hash) -> PathBuf {
        self.dir.join(format!("{}.part", hex(h)))
    }

    pub fn has(&self, h: &Hash) -> bool {
        self.path(h).is_file()
    }

    /// Copy a file in, returning its hash and size.
    pub fn add(&self, src: &Path) -> Result<(Hash, u64)> {
        let (h, n) = hash_file(src)?;
        if !self.has(&h) {
            let tmp = self.dir.join(format!("{}.tmp", hex(&h)));
            std::fs::copy(src, &tmp)?;
            // Check the copy, in case the file changed while it was read.
            if hash_file(&tmp)?.0 != h {
                let _ = std::fs::remove_file(&tmp);
                bail!("{} changed while it was being copied", src.display());
            }
            std::fs::rename(&tmp, self.path(&h))?;
        }
        Ok((h, n))
    }

    /// Hash a stored file again; a file that no longer matches is deleted.
    pub fn verify(&self, h: &Hash) -> bool {
        match hash_file(&self.path(h)) {
            Ok((got, _)) if &got == h => true,
            Ok(_) => {
                tracing::warn!(file = %hex(h), "a stored file no longer matches its hash; deleting it");
                let _ = std::fs::remove_file(self.path(h));
                false
            }
            Err(_) => false,
        }
    }

    /// Answer one request from a peer. `allowed` says whether this file may be shared.
    pub async fn serve(
        &self,
        mut send: iroh::endpoint::SendStream,
        mut recv: iroh::endpoint::RecvStream,
        allowed: impl Fn(&Hash) -> bool,
    ) -> Result<()> {
        let mut len = [0u8; 4];
        recv.read_exact(&mut len).await?;
        let len = u32::from_be_bytes(len) as usize;
        anyhow::ensure!(len < 1024, "file request too long");
        let mut buf = vec![0u8; len];
        recv.read_exact(&mut buf).await?;
        let req = FileRequest::decode(buf.as_slice())?;
        let Ok(h) = <Hash>::try_from(req.sha256.as_slice()) else { bail!("bad hash") };
        // A stored file that was altered since is deleted rather than sent.
        if !allowed(&h) || !self.has(&h) || (req.offset == 0 && !self.verify(&h)) {
            send.write_all(&NOT_HERE.to_be_bytes()).await?;
            send.finish()?;
            return Ok(());
        }
        let mut f = tokio::fs::File::open(self.path(&h)).await?;
        let size = f.metadata().await?.len();
        let offset = req.offset.min(size);
        tokio::io::AsyncSeekExt::seek(&mut f, std::io::SeekFrom::Start(offset)).await?;
        send.write_all(&(size - offset).to_be_bytes()).await?;
        // Test only: send a damaged copy, to check that the other home refuses it.
        let corrupt = std::env::var("DIRTBLOCK_TEST_CORRUPT_FILES").is_ok_and(|v| v == "1");
        let mut buf = vec![0u8; 64 * 1024];
        let mut first = true;
        loop {
            let n = f.read(&mut buf).await?;
            if n == 0 {
                break;
            }
            if corrupt && first {
                buf[0] ^= 0xff;
            }
            first = false;
            send.write_all(&buf[..n]).await?;
        }
        send.finish()?;
        Ok(())
    }

    /// Fetch a file from one peer, resuming a partial download. Ok(false): the peer does not have it.
    pub async fn fetch(&self, conn: &iroh::endpoint::Connection, h: &Hash, max_size: u64) -> Result<bool> {
        let part = self.part(h);
        let have = std::fs::metadata(&part).map(|m| m.len()).unwrap_or(0);
        let (mut send, mut recv) = conn.open_bi().await?;
        let req = FileRequest { sha256: h.to_vec(), offset: have, length: 0 }.encode_to_vec();
        send.write_all(&[REQUEST_TAG]).await?;
        send.write_all(&(req.len() as u32).to_be_bytes()).await?;
        send.write_all(&req).await?;
        send.finish()?;
        let mut n = [0u8; 8];
        recv.read_exact(&mut n).await?;
        let remaining = u64::from_be_bytes(n);
        if remaining == NOT_HERE {
            return Ok(false);
        }
        let limit = max_size.min(MAX_FILE);
        if have + remaining > limit {
            let _ = std::fs::remove_file(&part);
            bail!("the file is larger than its proposal says ({} > {limit} bytes)", have + remaining);
        }
        let mut out = tokio::fs::OpenOptions::new().create(true).append(true).open(&part).await?;
        let mut buf = vec![0u8; 64 * 1024];
        let mut got = 0u64;
        while got < remaining {
            let r = recv.read(&mut buf).await?.unwrap_or(0);
            if r == 0 {
                break;
            }
            out.write_all(&buf[..r]).await?;
            got += r as u64;
        }
        out.flush().await?;
        drop(out);
        if got < remaining {
            bail!("the transfer stopped after {} of {} bytes; it will resume", have + got, have + remaining);
        }
        let (sum, _) = hash_file(&part)?;
        if &sum != h {
            let _ = std::fs::remove_file(&part);
            bail!("hash mismatch: the copy received was altered; deleted");
        }
        std::fs::rename(&part, self.path(h))?;
        Ok(true)
    }
}

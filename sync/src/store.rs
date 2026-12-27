//! The change log: every change this home holds, its own and other homes', in one append-only
//! file. It is how a home that was away catches up: it says what it has (`Have`), and gets the
//! rest from here.
//!
//! File format: a run of frames, each a 4-byte big-endian length and an encoded `Change`. A torn
//! frame at the end (a crash mid-write) is cut off when the log is opened.

use crate::hlc;
use crate::pb::{Change, Stamp};
use anyhow::{Context, Result};
use prost::Message;
use std::collections::{BTreeMap, HashMap};
use std::fs::{File, OpenOptions};
use std::io::{BufReader, ErrorKind, Read, Seek, SeekFrom, Write};
use std::path::Path;

const MAX_CHANGE: u32 = 4 * 1024 * 1024;

pub struct Store {
    file: File,
    end: u64,
    /// home -> seq -> (offset of the encoded change, its length)
    index: HashMap<String, BTreeMap<u64, (u64, u32)>>,
    /// home -> highest seq with every seq from 1 up to it held
    contiguous: HashMap<String, u64>,
    latest: Option<Stamp>,
}

impl Store {
    pub fn open(dir: &Path) -> Result<Self> {
        std::fs::create_dir_all(dir)?;
        let path = dir.join("changes.log");
        let file = OpenOptions::new()
            .read(true)
            .append(true)
            .create(true)
            .open(&path)
            .with_context(|| format!("opening {}", path.display()))?;
        let mut store = Store { file, end: 0, index: HashMap::new(), contiguous: HashMap::new(), latest: None };

        let mut rd = BufReader::new(store.file.try_clone()?);
        rd.seek(SeekFrom::Start(0))?;
        let mut good: u64 = 0;
        loop {
            let mut len = [0u8; 4];
            match rd.read_exact(&mut len) {
                Ok(()) => {}
                Err(e) if e.kind() == ErrorKind::UnexpectedEof => break,
                Err(e) => return Err(e.into()),
            }
            let len = u32::from_be_bytes(len);
            if len > MAX_CHANGE {
                break;
            }
            let mut buf = vec![0u8; len as usize];
            if rd.read_exact(&mut buf).is_err() {
                break;
            }
            let Ok(c) = Change::decode(buf.as_slice()) else { break };
            store.note(&c, good + 4, len);
            good += 4 + len as u64;
        }
        let size = store.file.metadata()?.len();
        if size != good {
            tracing::warn!(kept = good, size, "cut a torn change off the end of the log");
            store.file.set_len(good)?;
        }
        store.end = good;
        let n: usize = store.index.values().map(|m| m.len()).sum();
        tracing::info!(changes = n, homes = store.index.len(), "change log opened");
        Ok(store)
    }

    fn note(&mut self, c: &Change, offset: u64, len: u32) {
        let Some(stamp) = &c.stamp else { return };
        let seqs = self.index.entry(stamp.home_id.clone()).or_default();
        seqs.insert(c.home_seq, (offset, len));
        let top = self.contiguous.entry(stamp.home_id.clone()).or_insert(0);
        while seqs.contains_key(&(*top + 1)) {
            *top += 1;
        }
        if self.latest.as_ref().is_none_or(|l| hlc::cmp(stamp, l).is_gt()) {
            self.latest = Some(stamp.clone());
        }
    }

    pub fn has(&self, home: &str, seq: u64) -> bool {
        self.index.get(home).is_some_and(|m| m.contains_key(&seq))
    }

    /// Highest seq held from a home (0 if none).
    pub fn max_seq(&self, home: &str) -> u64 {
        self.index.get(home).and_then(|m| m.keys().next_back().copied()).unwrap_or(0)
    }

    /// The newest stamp in the log, so the clock never runs behind what it already issued.
    pub fn latest(&self) -> Option<&Stamp> {
        self.latest.as_ref()
    }

    pub fn append(&mut self, c: &Change) -> Result<()> {
        let body = c.encode_to_vec();
        let len = body.len() as u32;
        let mut frame = Vec::with_capacity(4 + body.len());
        frame.extend_from_slice(&len.to_be_bytes());
        frame.extend_from_slice(&body);
        self.file.write_all(&frame)?;
        let offset = self.end + 4;
        self.end += frame.len() as u64;
        self.note(c, offset, len);
        Ok(())
    }

    /// What we hold: for each home, the highest seq with nothing missing below it.
    pub fn have(&self) -> HashMap<String, u64> {
        self.contiguous.clone()
    }

    /// Every change the holder of `have` is missing, oldest first by stamp.
    pub fn missing(&mut self, have: &HashMap<String, u64>, skip_home: Option<&str>) -> Result<Vec<Change>> {
        let mut wanted = Vec::new();
        for (home, seqs) in &self.index {
            if Some(home.as_str()) == skip_home {
                continue;
            }
            let from = have.get(home).copied().unwrap_or(0) + 1;
            wanted.extend(seqs.range(from..).map(|(_, at)| *at));
        }
        let mut out = Vec::with_capacity(wanted.len());
        for (offset, len) in wanted {
            self.file.seek(SeekFrom::Start(offset))?;
            let mut buf = vec![0u8; len as usize];
            self.file.read_exact(&mut buf)?;
            out.push(Change::decode(buf.as_slice())?);
        }
        out.sort_by(|a, b| match (&a.stamp, &b.stamp) {
            (Some(x), Some(y)) => hlc::cmp(x, y),
            _ => std::cmp::Ordering::Equal,
        });
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pb::{change::Body, ChatMessage};

    fn change(home: &str, seq: u64, t: i64) -> Change {
        Change {
            stamp: Some(Stamp { time_ms: t, counter: 0, home_id: home.into() }),
            home_seq: seq,
            player_id: vec![],
            body: Some(Body::Chat(ChatMessage { text: format!("{home}{seq}"), player_name: String::new() })),
        }
    }

    fn tmp(name: &str) -> std::path::PathBuf {
        let d = std::env::temp_dir().join(format!("dirtblock-store-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&d);
        d
    }

    #[test]
    fn reopen_and_catch_up() {
        let dir = tmp("reopen");
        {
            let mut s = Store::open(&dir).unwrap();
            s.append(&change("a", 1, 10)).unwrap();
            s.append(&change("b", 1, 5)).unwrap();
            s.append(&change("a", 2, 20)).unwrap();
            s.append(&change("a", 4, 40)).unwrap(); // seq 3 not here yet
        }
        let mut s = Store::open(&dir).unwrap();
        assert_eq!(s.have().get("a"), Some(&2));
        assert_eq!(s.max_seq("a"), 4);
        assert!(s.has("b", 1) && !s.has("a", 3));
        assert_eq!(s.latest().unwrap().time_ms, 40);
        let have = HashMap::from([("a".to_string(), 1)]);
        let got: Vec<_> = s.missing(&have, None).unwrap().iter().map(|c| c.home_seq * 100 + c.stamp.as_ref().unwrap().time_ms as u64).collect();
        // b1 (t5), a2 (t20), a4 (t40): sorted by time
        assert_eq!(got, vec![105, 220, 440]);
        assert_eq!(s.missing(&have, Some("a")).unwrap().len(), 1);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn torn_tail_is_cut() {
        let dir = tmp("torn");
        {
            let mut s = Store::open(&dir).unwrap();
            s.append(&change("a", 1, 10)).unwrap();
        }
        let path = dir.join("changes.log");
        let mut f = OpenOptions::new().append(true).open(&path).unwrap();
        f.write_all(&[0, 0, 0, 50, 1, 2, 3]).unwrap(); // a frame that never finished
        drop(f);
        let mut s = Store::open(&dir).unwrap();
        assert_eq!(s.have().get("a"), Some(&1));
        s.append(&change("a", 2, 20)).unwrap();
        drop(s);
        let s = Store::open(&dir).unwrap();
        assert_eq!(s.have().get("a"), Some(&2));
        let _ = std::fs::remove_dir_all(&dir);
    }
}

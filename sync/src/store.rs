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
use std::collections::{BTreeMap, HashMap, HashSet};
use std::fs::{File, OpenOptions};
use std::io::{BufReader, ErrorKind, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

const MAX_CHANGE: u32 = 4 * 1024 * 1024;

#[derive(Clone, Copy)]
struct At {
    offset: u64,
    len: u32,
    time_ms: i64,
    counter: u32,
}

pub struct Store {
    dir: PathBuf,
    file: File,
    end: u64,
    /// home -> seq -> where the encoded change is, and its stamp
    index: HashMap<String, BTreeMap<u64, At>>,
    /// Every stamp held, so a change sent twice (a game server resending after the link broke) is kept once
    stamps: HashSet<(String, i64, u32)>,
    /// home -> highest seq with every seq from 1 up to it held
    contiguous: HashMap<String, u64>,
    latest: Option<Stamp>,
    /// home -> every seq up to this is held without being in the log: it is in the world copy this
    /// home started from (crate::snapshot). Kept in `changes.base`.
    base: HashMap<String, u64>,
}

fn read_base(path: &Path) -> HashMap<String, u64> {
    let Ok(text) = std::fs::read_to_string(path) else { return HashMap::new() };
    text.lines()
        .filter_map(|l| {
            let (home, seq) = l.rsplit_once(' ')?;
            Some((home.to_string(), seq.parse().ok()?))
        })
        .collect()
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
        // Two services on one log would number different changes the same and split the homes.
        // After an update or a rollback the program before this one may take a moment to exit.
        let mut tries = 0;
        while file.try_lock().is_err() {
            tries += 1;
            if tries > 80 {
                anyhow::bail!("{} is in use by another dirtblock-sync; stop it first", path.display());
            }
            std::thread::sleep(std::time::Duration::from_millis(250));
        }
        let base = read_base(&dir.join("changes.base"));
        let mut store = Store { dir: dir.to_path_buf(), file, end: 0, index: HashMap::new(), stamps: HashSet::new(), contiguous: base.clone(), latest: None, base };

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
        seqs.insert(c.home_seq, At { offset, len, time_ms: stamp.time_ms, counter: stamp.counter });
        self.stamps.insert((stamp.home_id.clone(), stamp.time_ms, stamp.counter));
        let top = self.contiguous.entry(stamp.home_id.clone()).or_insert(0);
        while seqs.contains_key(&(*top + 1)) {
            *top += 1;
        }
        if self.latest.as_ref().is_none_or(|l| hlc::cmp(stamp, l).is_gt()) {
            self.latest = Some(stamp.clone());
        }
    }

    pub fn has(&self, home: &str, seq: u64) -> bool {
        seq <= self.base.get(home).copied().unwrap_or(0) || self.index.get(home).is_some_and(|m| m.contains_key(&seq))
    }

    /// Count every change up to `base` as held (they are in the world copy this home starts from),
    /// and save that beside the log.
    pub fn set_base(&mut self, base: &HashMap<String, u64>) -> Result<()> {
        let mut text = String::new();
        for (home, seq) in base {
            text.push_str(&format!("{home} {seq}\n"));
        }
        let path = self.dir.join("changes.base");
        let tmp = self.dir.join("changes.base.tmp");
        std::fs::write(&tmp, text)?;
        File::open(&tmp)?.sync_all()?;
        std::fs::rename(&tmp, &path)?;
        for (home, &seq) in base {
            let b = self.base.entry(home.clone()).or_insert(0);
            *b = (*b).max(seq);
            let top = self.contiguous.entry(home.clone()).or_insert(0);
            *top = (*top).max(seq);
            if let Some(seqs) = self.index.get(home) {
                while seqs.contains_key(&(*top + 1)) {
                    *top += 1;
                }
            }
        }
        Ok(())
    }

    /// Whether a change with exactly this stamp is held already.
    pub fn has_stamp(&self, s: &Stamp) -> bool {
        self.stamps.contains(&(s.home_id.clone(), s.time_ms, s.counter))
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

    /// The log's size in bytes.
    pub fn size(&self) -> u64 {
        self.end
    }

    /// Newest stamp time from a home (0 if none), to tell a home long gone.
    pub fn newest_from(&self, home: &str) -> i64 {
        self.index.get(home).map(|m| m.values().map(|a| a.time_ms).max().unwrap_or(0)).unwrap_or(0)
    }

    /// Rewrite the log with the changes in `trim` turned into stubs (crate::compact), and reopen it.
    /// Written beside it and renamed over it, so a crash leaves the old log or the new one whole.
    pub fn compact(&mut self, trim: &HashSet<(String, u64)>) -> Result<()> {
        let path = self.dir.join("changes.log");
        let tmp = self.dir.join("changes.log.new");
        {
            let mut out = std::io::BufWriter::new(File::create(&tmp).with_context(|| format!("creating {}", tmp.display()))?);
            let mut rd = BufReader::new(self.file.try_clone()?);
            rd.seek(SeekFrom::Start(0))?;
            let mut pos = 0u64;
            while pos < self.end {
                let mut len = [0u8; 4];
                rd.read_exact(&mut len)?;
                let n = u32::from_be_bytes(len);
                let mut buf = vec![0u8; n as usize];
                rd.read_exact(&mut buf)?;
                pos += 4 + n as u64;
                let c = Change::decode(buf.as_slice())?;
                let id = c.stamp.as_ref().map(|s| (s.home_id.clone(), c.home_seq));
                if id.is_some_and(|id| trim.contains(&id)) {
                    let body = crate::compact::stub(&c).encode_to_vec();
                    out.write_all(&(body.len() as u32).to_be_bytes())?;
                    out.write_all(&body)?;
                } else {
                    out.write_all(&len)?;
                    out.write_all(&buf)?;
                }
            }
            out.into_inner().map_err(|e| e.into_error())?.sync_all()?;
        }
        std::fs::rename(&tmp, &path)?;
        if let Ok(d) = File::open(&self.dir) {
            let _ = d.sync_all();
        }
        *self = Store::open(&self.dir.clone())?;
        Ok(())
    }

    /// What we hold: for each home, the highest seq with nothing missing below it.
    pub fn have(&self) -> HashMap<String, u64> {
        self.contiguous.clone()
    }

    /// Every change the holder of `have` is missing, oldest first by stamp. From `skip_home`
    /// only those stamped after `own_after`, if given (its own changes it lost in a crash).
    pub fn missing(&mut self, have: &HashMap<String, u64>, skip_home: Option<&str>, own_after: Option<&Stamp>) -> Result<Vec<Change>> {
        let mut wanted = Vec::new();
        for (home, seqs) in &self.index {
            if Some(home.as_str()) == skip_home {
                if let Some(after) = own_after {
                    wanted.extend(seqs.values().filter(|at| (at.time_ms, at.counter) > (after.time_ms, after.counter)).copied());
                }
                continue;
            }
            let from = have.get(home).copied().unwrap_or(0) + 1;
            wanted.extend(seqs.range(from..).map(|(_, at)| *at));
        }
        // For this home's own game server, in the order they were stored, which is the order the
        // game applied them: replaying two clashing changes in another order settles the clash
        // differently. For another home, in stamp order.
        let game = skip_home.is_some();
        if game {
            wanted.sort_by_key(|at| at.offset);
        }
        let mut out = Vec::with_capacity(wanted.len());
        for At { offset, len, .. } in wanted {
            self.file.seek(SeekFrom::Start(offset))?;
            let mut buf = vec![0u8; len as usize];
            self.file.read_exact(&mut buf)?;
            out.push(Change::decode(buf.as_slice())?);
        }
        if !game {
            out.sort_by(|a, b| match (&a.stamp, &b.stamp) {
                (Some(x), Some(y)) => hlc::cmp(x, y),
                _ => std::cmp::Ordering::Equal,
            });
        }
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
            body: Some(Body::Chat(ChatMessage { text: format!("{home}{seq}"), player_name: String::new(), ..Default::default() })),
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
        let got: Vec<_> = s.missing(&have, None, None).unwrap().iter().map(|c| c.home_seq * 100 + c.stamp.as_ref().unwrap().time_ms as u64).collect();
        // b1 (t5), a2 (t20), a4 (t40): sorted by time
        assert_eq!(got, vec![105, 220, 440]);
        assert_eq!(s.missing(&have, Some("a"), None).unwrap().len(), 1);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn compact_keeps_numbers_and_stamps() {
        let dir = tmp("compact");
        let mut s = Store::open(&dir).unwrap();
        for i in 1..=4 {
            s.append(&change("a", i, i as i64 * 10)).unwrap();
        }
        let before = s.size();
        s.compact(&HashSet::from([("a".to_string(), 2), ("a".to_string(), 3)])).unwrap();
        assert!(s.size() < before);
        assert_eq!(s.have().get("a"), Some(&4)); // still contiguous
        let all = s.missing(&HashMap::new(), None, None).unwrap();
        assert_eq!(all.len(), 4);
        assert!(all[1].body.is_none() && all[2].body.is_none() && all[0].body.is_some() && all[3].body.is_some());
        s.append(&change("a", 5, 50)).unwrap(); // and it still appends after reopening
        drop(s);
        let s = Store::open(&dir).unwrap();
        assert_eq!(s.have().get("a"), Some(&5));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn base_counts_as_held() {
        let dir = tmp("base");
        let mut s = Store::open(&dir).unwrap();
        s.append(&change("a", 2, 20)).unwrap(); // a vote kept below the copy
        s.append(&change("a", 6, 60)).unwrap(); // arrived early, after the copy
        s.set_base(&HashMap::from([("a".to_string(), 5)])).unwrap();
        assert_eq!(s.have().get("a"), Some(&6));
        assert!(s.has("a", 3) && s.has("a", 6) && !s.has("a", 7));
        // A home that holds up to 5 is sent only 6.
        assert_eq!(s.missing(&HashMap::from([("a".to_string(), 5)]), None, None).unwrap().len(), 1);
        drop(s);
        let s = Store::open(&dir).unwrap();
        assert_eq!(s.have().get("a"), Some(&6));
        assert!(s.has("a", 3));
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

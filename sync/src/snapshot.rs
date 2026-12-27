//! World copies for joining homes (docs/compaction.md, option B).
//!
//! A host asks its game server to save the world and zip it (the world folders and Dirtblock's
//! shared files). The game says which changes from each home its world held at the save; this
//! home's own changes up to then are added. Every change up to there that is never trimmed
//! (votes, host lists, invites, claims, player homes, the newest save of each player) goes into a
//! second file, the kept log. Both are stored by SHA-256 in `files/` and fetched like plugin files.
//!
//! A home that joins asks the hosts for their newest copy, fetches both files, adds the kept log
//! to its own log and counts everything up to the copy as held (`Store::set_base`). Its game server
//! puts the world in place at its next start; from then on it catches up from the copy on.
//!
//! Files in `data_dir`: `snapshots.pb` (this host's copies, newest last), `snapshot.joining`
//! (empty while asking, or the copy being fetched), `snapshot.install` (the copy waiting for the
//! game server to put it in place).

use crate::files::Files;
use crate::pb::{change, Change, SnapshotInfo, SnapshotList};
use crate::plugins::Hash;
use anyhow::{Context, Result};
use prost::Message;
use std::collections::{HashMap, HashSet};
use std::io::{BufWriter, Read, Write};
use std::path::{Path, PathBuf};

/// Copies a host keeps; older ones are deleted.
const KEEP: usize = 2;
/// A copy being made that has not finished in this long is given up on.
pub const MAKING_FOR: std::time::Duration = std::time::Duration::from_secs(30 * 60);

pub struct Snapshots {
    dir: PathBuf,
    /// This host's copies, newest last.
    pub list: Vec<SnapshotInfo>,
    /// Joining: None = not (or done); Some(None) = asking the hosts; Some(Some(c)) = fetching c.
    pub joining: Option<Option<SnapshotInfo>>,
    /// Hosts that said they have no copy, while asking.
    pub nones: HashSet<String>,
    /// A copy added to the log, waiting for the game server to put the world in place.
    pub install: Option<SnapshotInfo>,
    /// A copy being made: what the world held at the save (per home), when, and since when here.
    pub making: Option<(HashMap<String, u64>, i64, std::time::Instant)>,
}

fn decode_info(b: &[u8]) -> Option<SnapshotInfo> {
    SnapshotInfo::decode(b).ok().filter(|i| i.zip_sha256.len() == 32 && i.kept_sha256.len() == 32)
}

pub fn hash_of(b: &[u8]) -> Option<Hash> {
    <Hash>::try_from(b).ok()
}

impl Snapshots {
    pub fn open(dir: &Path) -> Self {
        let list = std::fs::read(dir.join("snapshots.pb"))
            .ok()
            .and_then(|b| SnapshotList::decode(b.as_slice()).ok())
            .map(|l| l.list)
            .unwrap_or_default();
        let joining = std::fs::read(dir.join("snapshot.joining")).ok().map(|b| decode_info(&b));
        let install = std::fs::read(dir.join("snapshot.install")).ok().and_then(|b| decode_info(&b));
        Self { dir: dir.to_path_buf(), list, joining, nones: HashSet::new(), install, making: None }
    }

    pub fn newest(&self) -> Option<&SnapshotInfo> {
        self.list.last()
    }

    /// Whether this file is one of this host's copies (so it may be sent to another home).
    pub fn holds(&self, h: &Hash) -> bool {
        self.list.iter().any(|i| i.zip_sha256 == h[..] || i.kept_sha256 == h[..])
    }

    pub fn set_joining(&mut self, j: Option<Option<SnapshotInfo>>) {
        let path = self.dir.join("snapshot.joining");
        let r = match &j {
            None => std::fs::remove_file(&path).or_else(|e| if e.kind() == std::io::ErrorKind::NotFound { Ok(()) } else { Err(e) }),
            Some(None) => std::fs::write(&path, b""),
            Some(Some(i)) => std::fs::write(&path, i.encode_to_vec()),
        };
        if let Err(e) = r {
            tracing::error!("saving {} failed: {e}", path.display());
        }
        self.nones.clear();
        self.joining = j;
    }

    pub fn set_install(&mut self, i: Option<SnapshotInfo>) {
        let path = self.dir.join("snapshot.install");
        let r = match &i {
            None => std::fs::remove_file(&path).or_else(|e| if e.kind() == std::io::ErrorKind::NotFound { Ok(()) } else { Err(e) }),
            Some(i) => std::fs::write(&path, i.encode_to_vec()),
        };
        if let Err(e) = r {
            tracing::error!("saving {} failed: {e}", path.display());
        }
        self.install = i;
    }

    /// Forget every copy (a home starting over from another's world), so none is offered again.
    pub fn forget_all(&mut self) -> Result<()> {
        self.list.clear();
        let tmp = self.dir.join("snapshots.pb.tmp");
        std::fs::write(&tmp, SnapshotList { list: vec![] }.encode_to_vec())?;
        std::fs::rename(&tmp, self.dir.join("snapshots.pb"))?;
        Ok(())
    }

    /// Add a finished copy; the oldest beyond KEEP is deleted with its files.
    pub fn add(&mut self, info: SnapshotInfo, files: &Files) -> Result<()> {
        self.list.push(info);
        while self.list.len() > KEEP {
            let old = self.list.remove(0);
            for h in [&old.zip_sha256, &old.kept_sha256] {
                if let Some(h) = hash_of(h) {
                    if !self.holds(&h) {
                        let _ = std::fs::remove_file(files.path(&h));
                    }
                }
            }
        }
        let tmp = self.dir.join("snapshots.pb.tmp");
        std::fs::write(&tmp, SnapshotList { list: self.list.clone() }.encode_to_vec())?;
        std::fs::rename(&tmp, self.dir.join("snapshots.pb"))?;
        Ok(())
    }
}

/// Changes a world copy cannot stand in for: kept even when the copy holds them.
pub fn kept(c: &Change) -> bool {
    matches!(
        c.body,
        Some(change::Body::Proposal(_))
            | Some(change::Body::Vote(_))
            | Some(change::Body::Hosts(_))
            | Some(change::Body::Invite(_))
            | Some(change::Body::Claim(_))
            | Some(change::Body::Clash(_))
            | Some(change::Body::Registration(_))
            | Some(change::Body::Player(_))
            | Some(change::Body::Release(_))
            | Some(change::Body::OpSeed(_))
            | Some(change::Body::Op(_))
            | Some(change::Body::WlSeed(_))
            | Some(change::Body::Wl(_))
            | Some(change::Body::SetSeed(_))
            | Some(change::Body::Set(_))
    )
}

/// The kept changes among `all` that `covers` holds: everything `kept` lets through, but only the
/// newest save of each player.
pub fn kept_part(all: Vec<Change>, covers: &HashMap<String, u64>) -> Vec<Change> {
    let held = |c: &Change| c.stamp.as_ref().is_some_and(|s| c.home_seq <= covers.get(&s.home_id).copied().unwrap_or(0));
    let mut newest_save: HashMap<Vec<u8>, (i64, u32, String, u64)> = HashMap::new();
    for c in all.iter().filter(|c| held(c)) {
        if let (Some(change::Body::Player(_)), Some(s)) = (&c.body, &c.stamp) {
            let k = (s.time_ms, s.counter, s.home_id.clone(), c.home_seq);
            let e = newest_save.entry(c.player_id.clone()).or_insert(k.clone());
            if (k.0, k.1) > (e.0, e.1) {
                *e = k;
            }
        }
    }
    all.into_iter()
        .filter(|c| held(c) && kept(c))
        .filter(|c| match (&c.body, &c.stamp) {
            (Some(change::Body::Player(_)), Some(s)) => newest_save.get(&c.player_id).is_some_and(|e| e.2 == s.home_id && e.3 == c.home_seq),
            _ => true,
        })
        .collect()
}

/// Write changes as a log file (the same frames as `changes.log`).
pub fn write_log(path: &Path, changes: &[Change]) -> Result<()> {
    let mut out = BufWriter::new(std::fs::File::create(path).with_context(|| format!("creating {}", path.display()))?);
    for c in changes {
        let b = c.encode_to_vec();
        out.write_all(&(b.len() as u32).to_be_bytes())?;
        out.write_all(&b)?;
    }
    out.into_inner().map_err(|e| e.into_error())?.sync_all()?;
    Ok(())
}

pub fn read_log(path: &Path) -> Result<Vec<Change>> {
    let mut f = std::io::BufReader::new(std::fs::File::open(path)?);
    let mut out = Vec::new();
    loop {
        let mut len = [0u8; 4];
        match f.read_exact(&mut len) {
            Ok(()) => {}
            Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => break,
            Err(e) => return Err(e.into()),
        }
        let n = u32::from_be_bytes(len) as usize;
        anyhow::ensure!(n <= 4 * 1024 * 1024, "a change in the kept log is too large");
        let mut buf = vec![0u8; n];
        f.read_exact(&mut buf)?;
        out.push(Change::decode(buf.as_slice())?);
    }
    Ok(out)
}

/// "a=3,b=7" (what the game server sends) into a map.
pub fn parse_covers(s: &str) -> HashMap<String, u64> {
    s.split(',')
        .filter_map(|kv| {
            let (k, v) = kv.rsplit_once('=')?;
            Some((k.trim().to_string(), v.trim().parse().ok()?))
        })
        .filter(|(k, _)| !k.is_empty())
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pb::{BlockChange, PlayerSave, Stamp, Vote};

    fn c(home: &str, seq: u64, t: i64, body: change::Body, player: &[u8]) -> Change {
        Change { stamp: Some(Stamp { home_id: home.into(), time_ms: t, counter: 0 }), home_seq: seq, player_id: player.to_vec(), body: Some(body) }
    }

    #[test]
    fn kept_part_keeps_votes_and_newest_saves_only_up_to_the_copy() {
        let block = || change::Body::Block(BlockChange::default());
        let vote = || change::Body::Vote(Vote::default());
        let save = || change::Body::Player(PlayerSave::default());
        let all = vec![
            c("a", 1, 10, block(), b""),
            c("a", 2, 20, vote(), b""),
            c("a", 3, 30, save(), b"p"),
            c("b", 1, 40, save(), b"p"), // newer save of p
            c("b", 2, 50, save(), b"q"),
            c("a", 4, 60, vote(), b""),  // after the copy
            c("b", 3, 70, save(), b"q"), // after the copy
        ];
        let covers = HashMap::from([("a".to_string(), 3), ("b".to_string(), 2)]);
        let got: Vec<(String, u64)> = kept_part(all, &covers).iter().map(|c| (c.stamp.as_ref().unwrap().home_id.clone(), c.home_seq)).collect();
        assert_eq!(got, vec![("a".into(), 2), ("b".into(), 1), ("b".into(), 2)]);
    }

    #[test]
    fn log_round_trip_and_covers() {
        let dir = std::env::temp_dir().join(format!("dirtblock-snap-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let p = dir.join("kept.log");
        let all = vec![c("a", 2, 20, change::Body::Vote(Vote::default()), b"")];
        write_log(&p, &all).unwrap();
        assert_eq!(read_log(&p).unwrap(), all);
        assert_eq!(parse_covers("a=3, b=7,,x"), HashMap::from([("a".to_string(), 3), ("b".to_string(), 7)]));
        let _ = std::fs::remove_dir_all(&dir);
    }
}

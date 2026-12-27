//! Plugin proposals and votes: which plugins are approved, worked out from the change log alone.
//!
//! - A proposal names one exact jar (by SHA-256) and config, or the removal of a plugin by name.
//! - Each host home casts one vote per proposal for an opped player there, and signs it with its
//!   key. A later vote from the same home replaces its earlier one. Silence counts as no.
//! - A proposal is approved once more than half of all hosts vote yes, and at least two different
//!   opped players cast those yes votes, all before it expires (7 days). Approval then stays.
//! - Any home can check every signature itself against the host list, so all homes reach the same
//!   answer from the same changes, in whatever order they arrive.

use crate::hlc;
use crate::pb::{PluginProposal, Stamp, Vote};
use iroh::{PublicKey, SecretKey, Signature};
use prost::Message;
use sha2::{Digest, Sha256};
use std::cmp::Ordering;
use std::collections::{BTreeMap, HashMap, HashSet};

pub const EXPIRY_MS: i64 = 7 * 24 * 3600 * 1000;
pub const MIN_PLAYERS: usize = 2;

pub type Hash = [u8; 32];

/// The hash a vote names: the proposal without its signature.
pub fn subject(p: &PluginProposal) -> Hash {
    let mut q = p.clone();
    q.signature.clear();
    Sha256::digest(q.encode_to_vec()).into()
}

fn proposal_msg(subject: &Hash) -> Vec<u8> {
    let mut m = b"dirtblock-proposal/1".to_vec();
    m.extend_from_slice(subject);
    m
}

fn vote_msg(v: &Vote) -> Vec<u8> {
    let mut m = b"dirtblock-vote/1".to_vec();
    m.extend_from_slice(&v.subject_sha256);
    m.push(v.approve as u8);
    m.extend_from_slice(&v.host_list_version.to_be_bytes());
    m.extend_from_slice(&(v.player_uuid.len() as u32).to_be_bytes());
    m.extend_from_slice(&v.player_uuid);
    m.extend_from_slice(v.home_id.as_bytes());
    m
}

pub fn sign_proposal(key: &SecretKey, p: &mut PluginProposal) {
    p.proposer_key = key.public().as_bytes().to_vec();
    p.signature.clear();
    p.signature = key.sign(&proposal_msg(&subject(p))).to_bytes().to_vec();
}

pub fn sign_vote(key: &SecretKey, v: &mut Vote) {
    v.host_key = key.public().as_bytes().to_vec();
    v.signature = key.sign(&vote_msg(v)).to_bytes().to_vec();
}

fn check(key_bytes: &[u8], sig: &[u8], msg: &[u8]) -> bool {
    let (Ok(k), Ok(s)) = (<[u8; 32]>::try_from(key_bytes), <[u8; 64]>::try_from(sig)) else { return false };
    let Ok(k) = PublicKey::from_bytes(&k) else { return false };
    k.verify(msg, &Signature::from_bytes(&s)).is_ok()
}

pub fn short(h: &[u8]) -> String {
    h.iter().take(4).map(|b| format!("{b:02x}")).collect()
}

pub fn hex(h: &[u8]) -> String {
    h.iter().map(|b| format!("{b:02x}")).collect()
}

#[derive(Clone, Debug, PartialEq)]
pub enum Status {
    Pending,
    Approved(Stamp),
    /// So many hosts said no that it cannot pass while they keep saying it.
    Rejected,
    Expired,
}

#[derive(Clone)]
pub struct Entry {
    pub proposal: PluginProposal,
    pub stamp: Stamp,
    /// Every valid vote seen, with its stamp.
    pub votes: Vec<(Stamp, Vote)>,
    pub status: Status,
}

impl Entry {
    /// Each host's latest vote that counts (stamped before expiry).
    pub fn current_votes(&self) -> BTreeMap<Vec<u8>, &Vote> {
        let mut sorted: Vec<&(Stamp, Vote)> = self.votes.iter().collect();
        sorted.sort_by(|a, b| hlc::cmp(&a.0, &b.0));
        let mut out = BTreeMap::new();
        for (s, v) in sorted {
            if s.time_ms <= self.proposal.expires_at {
                out.insert(v.host_key.clone(), v);
            }
        }
        out
    }
}

/// Something worth telling the ops about.
#[derive(Debug, PartialEq)]
pub enum Event {
    Proposed(Hash),
    Voted(Hash),
    Approved(Hash),
}

pub struct Registry {
    hosts: HashSet<Vec<u8>>,
    /// Version of the host list votes are cast against. Fixed at 1 until host-list votes exist.
    pub host_list_version: u64,
    pub entries: HashMap<Hash, Entry>,
    /// Votes for proposals not seen yet.
    waiting: HashMap<Hash, Vec<(Stamp, Vote)>>,
}

impl Registry {
    pub fn new(hosts: impl IntoIterator<Item = PublicKey>) -> Self {
        Self {
            hosts: hosts.into_iter().map(|k| k.as_bytes().to_vec()).collect(),
            host_list_version: 1,
            entries: HashMap::new(),
            waiting: HashMap::new(),
        }
    }

    pub fn host_count(&self) -> usize {
        self.hosts.len()
    }

    /// Yes votes needed: more than half of all hosts.
    pub fn majority(&self) -> usize {
        self.hosts.len() / 2 + 1
    }

    pub fn is_host(&self, key: &[u8]) -> bool {
        self.hosts.contains(key)
    }

    /// Signed by a host, and well formed.
    pub fn valid_proposal(&self, p: &PluginProposal) -> bool {
        let file_ok = p.remove || p.jar_sha256.len() == 32;
        file_ok && !p.name.is_empty() && self.is_host(&p.proposer_key)
            && check(&p.proposer_key, &p.signature, &proposal_msg(&subject(p)))
    }

    pub fn valid_vote(&self, v: &Vote) -> bool {
        v.subject_sha256.len() == 32 && v.player_uuid.len() == 16 && self.is_host(&v.host_key)
            && check(&v.host_key, &v.signature, &vote_msg(v))
    }

    pub fn add_proposal(&mut self, stamp: &Stamp, p: PluginProposal) -> Option<Event> {
        if !self.valid_proposal(&p) {
            tracing::warn!(name = %p.name, from = %p.proposed_by, "ignored a plugin proposal with a bad signature");
            return None;
        }
        let id = subject(&p);
        if self.entries.contains_key(&id) {
            return None;
        }
        let votes = self.waiting.remove(&id).unwrap_or_default();
        self.entries.insert(id, Entry { proposal: p, stamp: stamp.clone(), votes, status: Status::Pending });
        let approved = self.recount(&id);
        Some(if approved { Event::Approved(id) } else { Event::Proposed(id) })
    }

    pub fn add_vote(&mut self, stamp: &Stamp, v: Vote) -> Option<Event> {
        if !self.valid_vote(&v) {
            tracing::warn!(home = %v.home_id, "ignored a vote with a bad signature or from a home not on the host list");
            return None;
        }
        let id: Hash = v.subject_sha256.as_slice().try_into().ok()?;
        match self.entries.get_mut(&id) {
            Some(e) => {
                if e.votes.iter().any(|(s, _)| s == stamp) {
                    return None;
                }
                e.votes.push((stamp.clone(), v));
                let was = matches!(e.status, Status::Approved(_));
                let now = self.recount(&id);
                Some(if now && !was { Event::Approved(id) } else { Event::Voted(id) })
            }
            None => {
                self.waiting.entry(id).or_default().push((stamp.clone(), v));
                None
            }
        }
    }

    /// Work out a proposal's status from all its votes. True if it is approved.
    fn recount(&mut self, id: &Hash) -> bool {
        let majority = self.majority();
        let hosts = self.hosts.len();
        let e = self.entries.get_mut(id).unwrap();
        let mut sorted = e.votes.clone();
        sorted.sort_by(|a, b| hlc::cmp(&a.0, &b.0));
        // Replay in stamp order: approved at the first vote after which the rule held.
        let mut latest: HashMap<Vec<u8>, &Vote> = HashMap::new();
        let mut approved = None;
        for (s, v) in &sorted {
            if s.time_ms > e.proposal.expires_at {
                break;
            }
            latest.insert(v.host_key.clone(), v);
            let yes: Vec<&&Vote> = latest.values().filter(|v| v.approve).collect();
            let players: HashSet<&[u8]> = yes.iter().map(|v| v.player_uuid.as_slice()).collect();
            if yes.len() >= majority && players.len() >= MIN_PLAYERS {
                approved = Some(s.clone());
                break;
            }
        }
        e.status = match approved {
            Some(s) => Status::Approved(s),
            None => {
                let no = latest.values().filter(|v| !v.approve).count();
                if hosts - no < majority {
                    Status::Rejected
                } else if crate::hlc::wall_ms() > e.proposal.expires_at {
                    Status::Expired
                } else {
                    Status::Pending
                }
            }
        };
        matches!(e.status, Status::Approved(_))
    }

    /// Find a proposal by the start of its id (hex).
    pub fn find(&self, prefix: &str) -> Result<Hash, String> {
        let prefix = prefix.to_lowercase();
        let hits: Vec<&Hash> = self.entries.keys().filter(|k| hex(&k[..]).starts_with(&prefix)).collect();
        match hits.as_slice() {
            [one] => Ok(**one),
            [] => Err(format!("No proposal starts with {prefix}.")),
            _ => Err(format!("More than one proposal starts with {prefix}; give more of the id.")),
        }
    }

    /// The plugins that should be installed now: for each name, the latest approved proposal,
    /// unless that is a removal.
    pub fn active(&self) -> Vec<(&Hash, &PluginProposal)> {
        let mut by_name: HashMap<&str, (&Hash, &Entry, &Stamp)> = HashMap::new();
        for (id, e) in &self.entries {
            let Status::Approved(at) = &e.status else { continue };
            let key = e.proposal.name.as_str();
            let newer = match by_name.get(key) {
                Some((_, _, old)) => hlc::cmp(at, old) == Ordering::Greater,
                None => true,
            };
            if newer {
                by_name.insert(key, (id, e, at));
            }
        }
        let mut out: Vec<_> = by_name.into_values().filter(|(_, e, _)| !e.proposal.remove).map(|(id, e, _)| (id, &e.proposal)).collect();
        out.sort_by(|a, b| a.1.name.cmp(&b.1.name));
        out
    }

    /// Shared jars this home should hold: anything pending or active that is not no-share.
    pub fn wanted_files(&self) -> Vec<(Hash, u64)> {
        let mut out = Vec::new();
        for e in self.entries.values() {
            let p = &e.proposal;
            if p.remove || p.no_share {
                continue;
            }
            if matches!(e.status, Status::Pending | Status::Approved(_)) {
                if let Ok(h) = <Hash>::try_from(p.jar_sha256.as_slice()) {
                    out.push((h, p.size));
                }
                if let Ok(h) = <Hash>::try_from(p.config_sha256.as_slice()) {
                    out.push((h, u64::MAX));
                }
            }
        }
        out
    }

    /// May a peer fetch this file from us? Only files some proposal shares.
    pub fn shareable(&self, h: &Hash) -> bool {
        self.entries.values().any(|e| {
            !e.proposal.no_share && (e.proposal.jar_sha256 == h[..] || e.proposal.config_sha256 == h[..])
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn st(t: i64, home: &str) -> Stamp {
        Stamp { time_ms: t, counter: 0, home_id: home.into() }
    }

    struct Setup {
        keys: Vec<SecretKey>,
        reg: Registry,
    }

    fn setup(n: usize) -> Setup {
        let keys: Vec<SecretKey> = (0..n).map(|_| SecretKey::generate()).collect();
        let reg = Registry::new(keys.iter().map(|k| k.public()));
        Setup { keys, reg }
    }

    fn proposal(key: &SecretKey, name: &str, jar: u8, now: i64) -> PluginProposal {
        let mut p = PluginProposal {
            proposal_id: vec![jar; 16],
            name: name.into(),
            version: "1".into(),
            jar_sha256: vec![jar; 32],
            size: 10,
            proposed_by: "h0".into(),
            expires_at: now + EXPIRY_MS,
            ..Default::default()
        };
        sign_proposal(key, &mut p);
        p
    }

    fn vote(key: &SecretKey, id: &Hash, yes: bool, player: u8) -> Vote {
        let mut v = Vote {
            subject_sha256: id.to_vec(),
            host_list_version: 1,
            home_id: "h".into(),
            approve: yes,
            player_uuid: vec![player; 16],
            ..Default::default()
        };
        sign_vote(key, &mut v);
        v
    }

    fn now() -> i64 { crate::hlc::wall_ms() }

    #[test]
    fn majority_of_hosts_and_two_players() {
        let t0 = now();
        let Setup { keys, mut reg } = setup(3);
        let p = proposal(&keys[0], "Foo", 1, t0);
        let id = subject(&p);
        assert_eq!(reg.add_proposal(&st(t0, "h0"), p), Some(Event::Proposed(id)));
        // One host says yes: not a majority of 3
        reg.add_vote(&st(t0 + 1, "h0"), vote(&keys[0], &id, true, 7));
        assert_eq!(reg.entries[&id].status, Status::Pending);
        // A second host says yes, but for the same player: still pending
        reg.add_vote(&st(t0 + 2, "h1"), vote(&keys[1], &id, true, 7));
        assert_eq!(reg.entries[&id].status, Status::Pending);
        // That host changes its vote to a different opped player: approved
        assert_eq!(reg.add_vote(&st(t0 + 3, "h1"), vote(&keys[1], &id, true, 8)), Some(Event::Approved(id)));
        assert!(matches!(reg.entries[&id].status, Status::Approved(_)));
        assert_eq!(reg.active().len(), 1);
        // Approval stays even if a host later says no
        reg.add_vote(&st(t0 + 4, "h1"), vote(&keys[1], &id, false, 8));
        assert!(matches!(reg.entries[&id].status, Status::Approved(_)));
    }

    #[test]
    fn same_answer_in_any_order() {
        let t0 = now();
        let Setup { keys, mut reg } = setup(3);
        let p = proposal(&keys[0], "Foo", 1, t0);
        let id = subject(&p);
        let a = vote(&keys[0], &id, true, 1);
        let b = vote(&keys[2], &id, true, 2);
        // Votes before the proposal
        reg.add_vote(&st(t0 + 2, "h2"), b);
        reg.add_vote(&st(t0 + 1, "h0"), a);
        assert_eq!(reg.add_proposal(&st(t0, "h0"), p), Some(Event::Approved(id)));
    }

    #[test]
    fn forged_and_outsider_votes_do_not_count() {
        let t0 = now();
        let Setup { keys, mut reg } = setup(3);
        let outsider = SecretKey::generate();
        let p = proposal(&keys[0], "Foo", 1, t0);
        let id = subject(&p);
        reg.add_proposal(&st(t0, "h0"), p);
        reg.add_vote(&st(t0 + 1, "h0"), vote(&keys[0], &id, true, 1));
        // A key not on the host list
        assert_eq!(reg.add_vote(&st(t0 + 2, "x"), vote(&outsider, &id, true, 2)), None);
        // A host's key named, but signed by someone else
        let mut forged = vote(&outsider, &id, true, 2);
        forged.host_key = keys[1].public().as_bytes().to_vec();
        assert_eq!(reg.add_vote(&st(t0 + 3, "h1"), forged), None);
        // A real vote altered after signing (no -> yes)
        let mut altered = vote(&keys[2], &id, false, 2);
        altered.approve = true;
        assert_eq!(reg.add_vote(&st(t0 + 4, "h2"), altered), None);
        assert_eq!(reg.entries[&id].status, Status::Pending);
    }

    #[test]
    fn altered_proposal_is_ignored() {
        let t0 = now();
        let Setup { keys, mut reg } = setup(2);
        let mut p = proposal(&keys[0], "Foo", 1, t0);
        p.jar_sha256 = vec![9; 32]; // a different file than the one signed
        assert_eq!(reg.add_proposal(&st(t0, "h0"), p), None);
        let outsider = SecretKey::generate();
        assert_eq!(reg.add_proposal(&st(t0, "x"), proposal(&outsider, "Foo", 1, t0)), None);
    }

    #[test]
    fn late_votes_and_rejection() {
        let t0 = now();
        let Setup { keys, mut reg } = setup(3);
        let p = proposal(&keys[0], "Foo", 1, t0);
        let id = subject(&p);
        reg.add_proposal(&st(t0, "h0"), p);
        reg.add_vote(&st(t0 + 1, "h0"), vote(&keys[0], &id, true, 1));
        // After expiry: does not count
        reg.add_vote(&st(t0 + EXPIRY_MS + 1, "h1"), vote(&keys[1], &id, true, 2));
        assert!(!matches!(reg.entries[&id].status, Status::Approved(_)));

        let q = proposal(&keys[0], "Bar", 2, t0);
        let qid = subject(&q);
        reg.add_proposal(&st(t0, "h0"), q);
        reg.add_vote(&st(t0 + 1, "h1"), vote(&keys[1], &qid, false, 1));
        reg.add_vote(&st(t0 + 2, "h2"), vote(&keys[2], &qid, false, 2));
        assert_eq!(reg.entries[&qid].status, Status::Rejected);
    }

    #[test]
    fn updates_and_removals_replace() {
        let t0 = now();
        let Setup { keys, mut reg } = setup(2);
        let approve = |reg: &mut Registry, p: PluginProposal, t: i64| {
            let id = subject(&p);
            reg.add_proposal(&st(t, "h0"), p);
            reg.add_vote(&st(t + 1, "h0"), vote(&keys[0], &id, true, 1));
            reg.add_vote(&st(t + 2, "h1"), vote(&keys[1], &id, true, 2));
            id
        };
        let v1 = approve(&mut reg, proposal(&keys[0], "Foo", 1, t0), t0);
        assert_eq!(reg.active()[0].0, &v1);
        let v2 = approve(&mut reg, proposal(&keys[0], "Foo", 2, t0 + 10), t0 + 10);
        assert_eq!(reg.active().len(), 1);
        assert_eq!(reg.active()[0].0, &v2);
        let mut rm = proposal(&keys[0], "Foo", 0, t0 + 20);
        rm.remove = true;
        rm.jar_sha256.clear();
        sign_proposal(&keys[0], &mut rm);
        approve(&mut reg, rm, t0 + 20);
        assert!(reg.active().is_empty());
    }
}

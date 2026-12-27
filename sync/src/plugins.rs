//! Plugin proposals and votes: which plugins are approved, worked out from the change log alone.
//!
//! - A proposal names one exact jar (by SHA-256) and config, or the removal of a plugin by name.
//! - Each host home casts one vote per proposal for an opped player there, and signs it with its
//!   key. A later vote from the same home replaces its earlier one. Silence counts as no.
//! - A proposal is approved once more than half of all hosts vote yes, and at least two different
//!   opped players cast those yes votes, all before it expires (7 days). Approval then stays.
//! - Any home can check every signature itself against the host list, so all homes reach the same
//!   answer from the same changes, in whatever order they arrive. A vote counts only if its home
//!   was a host when it was cast (the host list changes by vote too: see `hosts`).
//! - Clash proposals (put back the earlier side of a long-split clash) use the same votes, and
//!   pass on more than half of all hosts voting yes, cast by at least one opped player.

use crate::hlc;
use crate::hosts::{self, HostBook};
use crate::pb::{ClashProposal, HostList, Invite, PluginProposal, Stamp, Vote};
use iroh::SecretKey;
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

/// The hash a vote on a clash names: the proposal without its signature.
pub fn clash_subject(p: &ClashProposal) -> Hash {
    let mut q = p.clone();
    q.signature.clear();
    Sha256::digest(q.encode_to_vec()).into()
}

fn clash_msg(subject: &Hash) -> Vec<u8> {
    let mut m = b"dirtblock-clash/1".to_vec();
    m.extend_from_slice(subject);
    m
}

pub fn sign_clash(key: &SecretKey, p: &mut ClashProposal) {
    p.proposer_key = key.public().as_bytes().to_vec();
    p.signature.clear();
    p.signature = key.sign(&clash_msg(&clash_subject(p))).to_bytes().to_vec();
}

pub fn valid_clash(p: &ClashProposal) -> bool {
    p.standing.is_some() && !p.restore_state.is_empty() && check(&p.proposer_key, &p.signature, &clash_msg(&clash_subject(p)))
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

use hosts::check;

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

#[derive(Clone)]
pub struct ClashEntry {
    pub proposal: ClashProposal,
    pub stamp: Stamp,
    pub votes: Vec<(Stamp, Vote)>,
    pub status: Status,
}

/// Something worth telling the ops about.
#[derive(Debug, PartialEq)]
pub enum Event {
    Proposed(Hash),
    Voted(Hash),
    Approved(Hash),
    /// An approval that no longer holds: a host list change it was counted without arrived late.
    Withdrawn(Hash),
    HostProposed(Hash),
    HostVoted(Hash),
    /// A new host list was approved (its hash).
    HostsChanged(Hash),
    ClashProposed(Hash),
    ClashVoted(Hash),
    /// Hosts voted to put the earlier block back.
    ClashApproved(Hash),
    Op(crate::ops::Event),
}

/// What a proposal id names.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Kind {
    Plugin,
    Hosts,
    Clash,
    Op,
}

pub struct Registry {
    pub book: HostBook,
    pub entries: HashMap<Hash, Entry>,
    pub clashes: HashMap<Hash, ClashEntry>,
    pub ops: crate::ops::Ops,
    /// Votes for proposals not seen yet.
    waiting: HashMap<Hash, Vec<(Stamp, Vote)>>,
}

impl Registry {
    pub fn new(book: HostBook) -> Self {
        Self { book, entries: HashMap::new(), clashes: HashMap::new(), ops: Default::default(), waiting: HashMap::new() }
    }

    pub fn host_count(&self) -> usize {
        self.book.current_keys().len()
    }

    /// Yes votes needed: more than half of all hosts.
    pub fn majority(&self) -> usize {
        self.book.majority()
    }

    pub fn host_list_version(&self) -> u64 {
        self.book.version()
    }

    pub fn is_host(&self, key: &[u8]) -> bool {
        self.book.is_host(key)
    }

    /// Well formed and signed by the key it names. Whether that key belongs to a host is
    /// checked when counting, against the host list of the moment.
    pub fn valid_proposal(&self, p: &PluginProposal) -> bool {
        let file_ok = p.remove || p.jar_sha256.len() == 32;
        file_ok && !p.name.is_empty() && check(&p.proposer_key, &p.signature, &proposal_msg(&subject(p)))
    }

    pub fn valid_vote(&self, v: &Vote) -> bool {
        v.subject_sha256.len() == 32 && v.player_uuid.len() == 16 && check(&v.host_key, &v.signature, &vote_msg(v))
    }

    pub fn add_proposal(&mut self, stamp: &Stamp, p: PluginProposal) -> Vec<Event> {
        if !self.valid_proposal(&p) {
            tracing::warn!(name = %p.name, from = %p.proposed_by, "ignored a plugin proposal with a bad signature");
            return vec![];
        }
        let id = subject(&p);
        if self.entries.contains_key(&id) {
            return vec![];
        }
        let votes = self.waiting.remove(&id).unwrap_or_default();
        self.entries.insert(id, Entry { proposal: p, stamp: stamp.clone(), votes, status: Status::Pending });
        let approved = self.recount(&id);
        vec![if approved { Event::Approved(id) } else { Event::Proposed(id) }]
    }

    pub fn add_clash(&mut self, stamp: &Stamp, p: ClashProposal) -> Vec<Event> {
        if !valid_clash(&p) {
            tracing::warn!(from = %p.proposed_by, "ignored a clash proposal with a bad signature");
            return vec![];
        }
        let id = clash_subject(&p);
        if self.clashes.contains_key(&id) {
            return vec![];
        }
        let votes = self.waiting.remove(&id).unwrap_or_default();
        self.clashes.insert(id, ClashEntry { proposal: p, stamp: stamp.clone(), votes, status: Status::Pending });
        let approved = self.recount_clash(&id);
        vec![if approved { Event::ClashApproved(id) } else { Event::ClashProposed(id) }]
    }

    pub fn add_host_list(&mut self, stamp: &Stamp, l: HostList) -> Vec<Event> {
        if !hosts::valid_list(&l) {
            tracing::warn!(from = %l.proposed_by, "ignored a host list with a bad signature");
            return vec![];
        }
        let Some(id) = self.book.add_proposal(stamp, l) else { return vec![] };
        for (s, v) in self.waiting.remove(&id).unwrap_or_default() {
            self.book.add_vote(&id, &s, v);
        }
        let mut out = vec![Event::HostProposed(id)];
        out.extend(self.recount_hosts());
        out
    }

    pub fn add_invite(&mut self, stamp: &Stamp, i: Invite) -> Vec<Event> {
        if !hosts::valid_invite(&i) {
            tracing::warn!(from = %i.by_home, "ignored an invite with a bad signature");
            return vec![];
        }
        self.book.add_invite(stamp, i);
        self.recount_hosts()
    }

    pub fn add_op_seed(&mut self, stamp: &Stamp, s: crate::pb::OpSeed) -> Vec<Event> {
        self.ops.add_seed(&self.book, stamp, s).into_iter().map(Event::Op).collect()
    }

    pub fn add_wl_seed(&mut self, stamp: &Stamp, s: crate::pb::WhitelistSeed) -> Vec<Event> {
        self.ops.add_wl_seed(&self.book, stamp, s).into_iter().map(Event::Op).collect()
    }

    pub fn add_wl(&mut self, stamp: &Stamp, c: crate::pb::WhitelistChange) -> Vec<Event> {
        self.ops.add_wl(&self.book, stamp, c).into_iter().map(Event::Op).collect()
    }

    pub fn add_set_seed(&mut self, stamp: &Stamp, s: crate::pb::SettingSeed) -> Vec<Event> {
        self.ops.add_set_seed(&self.book, stamp, s).into_iter().map(Event::Op).collect()
    }

    pub fn add_set(&mut self, stamp: &Stamp, c: crate::pb::SettingChange) -> Vec<Event> {
        self.ops.add_set(&self.book, stamp, c).into_iter().map(Event::Op).collect()
    }

    pub fn add_op(&mut self, stamp: &Stamp, p: crate::pb::OpProposal) -> Vec<Event> {
        if !crate::ops::valid_proposal(&p) {
            tracing::warn!(from = %p.proposed_by, "ignored an op proposal with a bad signature");
            return vec![];
        }
        let early = self.waiting.remove(&crate::ops::subject(&p)).unwrap_or_default();
        self.ops.add_proposal(&self.book, stamp, p, early).into_iter().map(Event::Op).collect()
    }

    /// Approve host lists that have enough votes; plugin votes are then counted again.
    fn recount_hosts(&mut self) -> Vec<Event> {
        let changed = self.book.recount();
        if changed.is_empty() {
            return vec![];
        }
        let mut out: Vec<Event> = changed.into_iter().map(Event::HostsChanged).collect();
        out.extend(self.ops.recompute(&self.book).into_iter().map(Event::Op));
        // Every plugin, approved ones too: votes that arrived before the host list they came
        // after were counted with the wrong hosts. The count is the same at every home once each
        // has the whole log.
        let ids: Vec<Hash> = self.entries.keys().copied().collect();
        for id in ids {
            let was = matches!(self.entries[&id].status, Status::Approved(_));
            let now = self.recount(&id);
            if now && !was {
                out.push(Event::Approved(id));
            } else if was && !now {
                out.push(Event::Withdrawn(id));
            }
        }
        // A block put back stays put back, so only new approvals matter here.
        let ids: Vec<Hash> = self.clashes.keys().copied().collect();
        for id in ids {
            let was = matches!(self.clashes[&id].status, Status::Approved(_));
            if !was && self.recount_clash(&id) {
                out.push(Event::ClashApproved(id));
            }
        }
        out
    }

    pub fn add_vote(&mut self, stamp: &Stamp, v: Vote) -> Vec<Event> {
        if !self.valid_vote(&v) {
            tracing::warn!(home = %v.home_id, "ignored a vote with a bad signature");
            return vec![];
        }
        let Ok(id) = <Hash>::try_from(v.subject_sha256.as_slice()) else { return vec![] };
        if self.book.proposals.contains_key(&id) {
            if !self.book.add_vote(&id, stamp, v) {
                return vec![];
            }
            let mut out = vec![Event::HostVoted(id)];
            out.extend(self.recount_hosts());
            return out;
        }
        if self.ops.has(&id) {
            return self.ops.add_vote(&self.book, stamp, v).unwrap_or_default().into_iter().map(Event::Op).collect();
        }
        if let Some(e) = self.clashes.get_mut(&id) {
            if e.votes.iter().any(|(s, _)| s == stamp) {
                return vec![];
            }
            e.votes.push((stamp.clone(), v));
            let was = matches!(e.status, Status::Approved(_));
            let now = self.recount_clash(&id);
            return vec![if now && !was { Event::ClashApproved(id) } else { Event::ClashVoted(id) }];
        }
        match self.entries.get_mut(&id) {
            Some(e) => {
                if e.votes.iter().any(|(s, _)| s == stamp) {
                    return vec![];
                }
                e.votes.push((stamp.clone(), v));
                let was = matches!(e.status, Status::Approved(_));
                let now = self.recount(&id);
                vec![if now && !was { Event::Approved(id) } else { Event::Voted(id) }]
            }
            None => {
                self.waiting.entry(id).or_default().push((stamp.clone(), v));
                vec![]
            }
        }
    }

    /// Work out a proposal's status from all its votes. True if it is approved.
    fn recount(&mut self, id: &Hash) -> bool {
        let e = self.entries.get_mut(id).unwrap();
        e.status = count(&self.book, &e.votes, e.proposal.expires_at, MIN_PLAYERS);
        matches!(e.status, Status::Approved(_))
    }

    fn recount_clash(&mut self, id: &Hash) -> bool {
        let e = self.clashes.get_mut(id).unwrap();
        // Once approved it stays: the block may have been put back already.
        if matches!(e.status, Status::Approved(_)) {
            return true;
        }
        e.status = count(&self.book, &e.votes, e.proposal.expires_at, 1);
        matches!(e.status, Status::Approved(_))
    }

    /// Yes and no votes that count now, and the distinct players behind the yes votes.
    pub fn clash_tally(&self, id: &Hash) -> (usize, usize) {
        let e = &self.clashes[id];
        let hosts = self.book.current_keys();
        let mut sorted: Vec<&(Stamp, Vote)> = e.votes.iter().filter(|(s, _)| s.time_ms <= e.proposal.expires_at).collect();
        sorted.sort_by(|a, b| hlc::cmp(&a.0, &b.0));
        let mut latest: BTreeMap<&[u8], bool> = BTreeMap::new();
        for (_, v) in sorted {
            if hosts.contains(&v.host_key) {
                latest.insert(v.host_key.as_slice(), v.approve);
            }
        }
        let yes = latest.values().filter(|a| **a).count();
        (yes, latest.len() - yes)
    }

    /// Find a plugin proposal by the start of its id (hex).
    pub fn find(&self, prefix: &str) -> Result<Hash, String> {
        match self.find_any(prefix)? {
            (Kind::Plugin, h) => Ok(h),
            (Kind::Hosts, _) => Err(format!("{prefix} is a host list proposal, not a plugin.")),
            (Kind::Clash, _) => Err(format!("{prefix} is a clash proposal, not a plugin.")),
            (Kind::Op, _) => Err(format!("{prefix} is an op vote, not a plugin.")),
        }
    }

    /// Find a plugin or host list proposal by the start of its id (hex).
    pub fn find_any(&self, prefix: &str) -> Result<(Kind, Hash), String> {
        let prefix = prefix.to_lowercase();
        let mut hits: Vec<(Kind, Hash)> = self.entries.keys().filter(|k| hex(&k[..]).starts_with(&prefix)).map(|h| (Kind::Plugin, *h)).collect();
        hits.extend(self.book.find(&prefix).into_iter().map(|h| (Kind::Hosts, h)));
        hits.extend(self.clashes.keys().filter(|k| hex(&k[..]).starts_with(&prefix)).map(|h| (Kind::Clash, *h)));
        hits.extend(self.ops.find(&prefix).into_iter().map(|h| (Kind::Op, h)));
        if prefix.is_empty() {
            return Err("Give the proposal's id.".into());
        }
        match hits.as_slice() {
            [one] => Ok(*one),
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

/// A proposal's status from its votes: replayed in stamp order, approved at the first vote after
/// which more than half of the hosts of that moment had voted yes (their latest votes), cast by at
/// least `min_players` different opped players, before it expired.
fn count(book: &HostBook, votes: &[(Stamp, Vote)], expires_at: i64, min_players: usize) -> Status {
    let mut sorted = votes.to_vec();
    sorted.sort_by(|a, b| hlc::cmp(&a.0, &b.0));
    let mut latest: HashMap<Vec<u8>, &Vote> = HashMap::new();
    for (s, v) in &sorted {
        if s.time_ms > expires_at {
            break;
        }
        let hosts_then = book.hosts_at(s);
        if !hosts_then.contains(&v.host_key) {
            continue;
        }
        latest.insert(v.host_key.clone(), v);
        let majority = hosts_then.len() / 2 + 1;
        let yes: Vec<&&Vote> = latest.iter().filter(|(k, v)| v.approve && hosts_then.contains(*k)).map(|(_, v)| v).collect();
        let players: HashSet<&[u8]> = yes.iter().map(|v| v.player_uuid.as_slice()).collect();
        if yes.len() >= majority && players.len() >= min_players {
            return Status::Approved(s.clone());
        }
    }
    let hosts = book.current_keys();
    let majority = book.majority();
    let no = latest.iter().filter(|(k, v)| !v.approve && hosts.contains(*k)).count();
    if hosts.len() - no < majority {
        Status::Rejected
    } else if crate::hlc::wall_ms() > expires_at {
        Status::Expired
    } else {
        Status::Pending
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pb::change::Body;

    fn st(t: i64, home: &str) -> Stamp {
        Stamp { time_ms: t, counter: 0, home_id: home.into() }
    }

    struct Setup {
        keys: Vec<SecretKey>,
        reg: Registry,
    }

    fn setup(n: usize) -> Setup {
        let keys: Vec<SecretKey> = (0..n).map(|_| SecretKey::generate()).collect();
        let book = HostBook::genesis(keys.iter().map(|k| crate::pb::Host { public_key: k.public().as_bytes().to_vec(), ..Default::default() }).collect());
        let reg = Registry::new(book);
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

    fn host(k: &SecretKey) -> crate::pb::Host {
        crate::pb::Host { public_key: k.public().as_bytes().to_vec(), ..Default::default() }
    }

    #[test]
    fn a_joiner_replaying_history_counts_votes_by_the_hosts_of_their_time() {
        let t0 = now();
        let Setup { keys, mut reg } = setup(3);
        let new: Vec<SecretKey> = (0..2).map(|_| SecretKey::generate()).collect();
        // Plugin approved by 2 of 3 hosts with two players.
        let p = proposal(&keys[0], "Foo", 1, t0);
        let pid = subject(&p);
        let mut log: Vec<(Stamp, Body)> = vec![(st(t0, "h0"), Body::Proposal(p))];
        log.push((st(t0 + 1, "h0"), Body::Vote(vote(&keys[0], &pid, true, 7))));
        log.push((st(t0 + 2, "h1"), Body::Vote(vote(&keys[1], &pid, true, 8))));
        // Then the hosts grow to five (2 of 3 yes).
        let mut l = crate::pb::HostList {
            version: 2,
            hosts: keys.iter().chain(new.iter()).map(host).collect(),
            previous_sha256: crate::hosts::list_hash(reg.book.current()).to_vec(),
            expires_at: t0 + crate::hosts::EXPIRY_MS,
            ..Default::default()
        };
        crate::hosts::sign_list(&keys[2], &mut l);
        let lid = crate::hosts::list_hash(&l);
        log.push((st(t0 + 10, "h2"), Body::Hosts(l)));
        log.push((st(t0 + 11, "h2"), Body::Vote(vote(&keys[2], &lid, true, 9))));
        log.push((st(t0 + 12, "h0"), Body::Vote(vote(&keys[0], &lid, true, 7))));
        // A second plugin after the change: 2 yes is no longer a majority of 5.
        let q = proposal(&keys[0], "Bar", 2, t0);
        let qid = subject(&q);
        log.push((st(t0 + 20, "h0"), Body::Proposal(q)));
        log.push((st(t0 + 21, "h0"), Body::Vote(vote(&keys[0], &qid, true, 7))));
        log.push((st(t0 + 22, "h1"), Body::Vote(vote(&keys[1], &qid, true, 8))));

        let apply = |reg: &mut Registry, order: &[usize]| {
            for &i in order {
                let (s, b) = log[i].clone();
                match b {
                    Body::Proposal(p) => { reg.add_proposal(&s, p); }
                    Body::Vote(v) => { reg.add_vote(&s, v); }
                    Body::Hosts(l) => { reg.add_host_list(&s, l); }
                    _ => unreachable!(),
                }
            }
        };
        let fwd: Vec<usize> = (0..log.len()).collect();
        apply(&mut reg, &fwd);
        assert_eq!(reg.book.version(), 2);
        assert_eq!(reg.entries[&pid].status, Status::Approved(st(t0 + 2, "h1")));
        assert_eq!(reg.entries[&qid].status, Status::Pending);
        // A new home replays the same log in another order (as a catch-up might deliver it).
        let mut fresh = setup(0).reg;
        fresh.book = HostBook::genesis(keys.iter().map(host).collect());
        let mut rev = fwd.clone();
        rev.reverse();
        apply(&mut fresh, &rev);
        assert_eq!(fresh.book.version(), 2);
        assert_eq!(fresh.entries[&pid].status, Status::Approved(st(t0 + 2, "h1")));
        assert_eq!(fresh.entries[&qid].status, Status::Pending);
    }

    #[test]
    fn clash_votes_need_a_majority_of_hosts_only() {
        let t0 = now();
        let Setup { keys, mut reg } = setup(3);
        let mut p = ClashProposal {
            dimension: "minecraft:overworld".into(), x: 1, y: 2, z: 3,
            restore_state: "minecraft:stone".into(), standing_state: "minecraft:dirt".into(),
            standing: Some(st(t0 - 1, "h1")), proposed_by: "h0".into(), expires_at: t0 + EXPIRY_MS,
            ..Default::default()
        };
        sign_clash(&keys[0], &mut p);
        let id = clash_subject(&p);
        // Late votes wait for the proposal.
        assert!(reg.add_vote(&st(t0 + 2, "h1"), vote(&keys[1], &id, true, 7)).is_empty());
        assert_eq!(reg.add_clash(&st(t0, "h0"), p.clone()), vec![Event::ClashProposed(id)]);
        assert_eq!(reg.clash_tally(&id), (1, 0));
        // A second host, the same player: a majority of 3, approved (one player is enough here).
        assert_eq!(reg.add_vote(&st(t0 + 3, "h0"), vote(&keys[0], &id, true, 7)), vec![Event::ClashApproved(id)]);
        // It stays approved.
        reg.add_vote(&st(t0 + 4, "h1"), vote(&keys[1], &id, false, 7));
        assert!(matches!(reg.clashes[&id].status, Status::Approved(_)));
        assert_eq!(reg.find_any(&hex(&id[..2])).unwrap(), (Kind::Clash, id));
        // An altered proposal does not count.
        let mut bad = p.clone();
        bad.restore_state = "minecraft:tnt".into();
        assert!(reg.add_clash(&st(t0 + 5, "h0"), bad).is_empty());
        // Two hosts saying no out of three: rejected.
        let mut q = p.clone();
        q.x = 9;
        sign_clash(&keys[0], &mut q);
        let qid = clash_subject(&q);
        reg.add_clash(&st(t0 + 6, "h0"), q);
        reg.add_vote(&st(t0 + 7, "h1"), vote(&keys[1], &qid, false, 7));
        reg.add_vote(&st(t0 + 8, "h2"), vote(&keys[2], &qid, false, 8));
        assert_eq!(reg.clashes[&qid].status, Status::Rejected);
    }

    #[test]
    fn majority_of_hosts_and_two_players() {
        let t0 = now();
        let Setup { keys, mut reg } = setup(3);
        let p = proposal(&keys[0], "Foo", 1, t0);
        let id = subject(&p);
        assert_eq!(reg.add_proposal(&st(t0, "h0"), p), vec![Event::Proposed(id)]);
        // One host says yes: not a majority of 3
        reg.add_vote(&st(t0 + 1, "h0"), vote(&keys[0], &id, true, 7));
        assert_eq!(reg.entries[&id].status, Status::Pending);
        // A second host says yes, but for the same player: still pending
        reg.add_vote(&st(t0 + 2, "h1"), vote(&keys[1], &id, true, 7));
        assert_eq!(reg.entries[&id].status, Status::Pending);
        // That host changes its vote to a different opped player: approved
        assert_eq!(reg.add_vote(&st(t0 + 3, "h1"), vote(&keys[1], &id, true, 8)), vec![Event::Approved(id)]);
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
        assert_eq!(reg.add_proposal(&st(t0, "h0"), p), vec![Event::Approved(id)]);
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
        // A key not on the host list: kept, but not counted
        reg.add_vote(&st(t0 + 2, "x"), vote(&outsider, &id, true, 2));
        assert_eq!(reg.entries[&id].status, Status::Pending);
        // A host's key named, but signed by someone else
        let mut forged = vote(&outsider, &id, true, 2);
        forged.host_key = keys[1].public().as_bytes().to_vec();
        assert_eq!(reg.add_vote(&st(t0 + 3, "h1"), forged), vec![]);
        // A real vote altered after signing (no -> yes)
        let mut altered = vote(&keys[2], &id, false, 2);
        altered.approve = true;
        assert_eq!(reg.add_vote(&st(t0 + 4, "h2"), altered), vec![]);
        assert_eq!(reg.entries[&id].status, Status::Pending);
    }

    #[test]
    fn altered_proposal_is_ignored() {
        let t0 = now();
        let Setup { keys, mut reg } = setup(2);
        let mut p = proposal(&keys[0], "Foo", 1, t0);
        p.jar_sha256 = vec![9; 32]; // a different file than the one signed
        assert_eq!(reg.add_proposal(&st(t0, "h0"), p), vec![]);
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

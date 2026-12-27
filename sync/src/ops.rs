//! The shared op list: who is an op at every home, worked out from the change log alone.
//!
//! - Each home's first `OpSeed` (the ops it had when it first ran with shared ops) starts the list.
//! - After that a player becomes an op, or stops being one, only by an `OpProposal` that more than
//!   half of the ops of the moment vote yes on before it expires. A player being deopped does not
//!   vote. An op may drop their own op without a vote.
//! - A vote is an ordinary `Vote` naming the proposal's hash, cast for one op (player_uuid) and
//!   signed by that op's home, which must be a host when it is cast. An op's latest vote counts.
//! - Everything is replayed in stamp order on each change, so every home reaches the same list
//!   from the same changes, in whatever order they arrive.

use crate::hlc;
use crate::hosts::{check, HostBook};
use crate::pb::{OpEntry, OpProposal, OpSeed, SettingChange, SettingSeed, Stamp, Vote, WhitelistChange, WhitelistSeed};
use iroh::SecretKey;
use prost::Message;
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, HashMap, HashSet};

pub type Hash = [u8; 32];

pub fn subject(p: &OpProposal) -> Hash {
    let mut q = p.clone();
    q.signature.clear();
    Sha256::digest(q.encode_to_vec()).into()
}

fn proposal_msg(h: &Hash) -> Vec<u8> {
    let mut m = b"dirtblock-op/1".to_vec();
    m.extend_from_slice(h);
    m
}

fn seed_msg(s: &OpSeed) -> Vec<u8> {
    let mut q = s.clone();
    q.signature.clear();
    let mut m = b"dirtblock-opseed/1".to_vec();
    m.extend_from_slice(&Sha256::digest(q.encode_to_vec()));
    m
}

pub fn sign_proposal(key: &SecretKey, p: &mut OpProposal) {
    p.proposer_key = key.public().as_bytes().to_vec();
    p.signature.clear();
    p.signature = key.sign(&proposal_msg(&subject(p))).to_bytes().to_vec();
}

pub fn sign_seed(key: &SecretKey, s: &mut OpSeed) {
    s.host_key = key.public().as_bytes().to_vec();
    s.signature.clear();
    s.signature = key.sign(&seed_msg(s)).to_bytes().to_vec();
}

fn wl_seed_msg(s: &WhitelistSeed) -> Vec<u8> {
    let mut q = s.clone();
    q.signature.clear();
    let mut m = b"dirtblock-wlseed/1".to_vec();
    m.extend_from_slice(&Sha256::digest(q.encode_to_vec()));
    m
}

fn wl_msg(c: &WhitelistChange) -> Vec<u8> {
    let mut q = c.clone();
    q.signature.clear();
    let mut m = b"dirtblock-wl/1".to_vec();
    m.extend_from_slice(&Sha256::digest(q.encode_to_vec()));
    m
}

pub fn sign_wl_seed(key: &SecretKey, s: &mut WhitelistSeed) {
    s.host_key = key.public().as_bytes().to_vec();
    s.signature.clear();
    s.signature = key.sign(&wl_seed_msg(s)).to_bytes().to_vec();
}

pub fn sign_wl(key: &SecretKey, c: &mut WhitelistChange) {
    c.host_key = key.public().as_bytes().to_vec();
    c.signature.clear();
    c.signature = key.sign(&wl_msg(c)).to_bytes().to_vec();
}

pub fn valid_wl_seed(s: &WhitelistSeed) -> bool {
    !s.home_id.is_empty() && check(&s.host_key, &s.signature, &wl_seed_msg(s))
}

pub fn valid_wl(c: &WhitelistChange) -> bool {
    c.player.as_ref().is_some_and(|e| e.player_uuid.len() == 16) && !c.home_id.is_empty() && check(&c.host_key, &c.signature, &wl_msg(c))
}

fn hashed_msg(tag: &[u8], body: Vec<u8>) -> Vec<u8> {
    let mut m = tag.to_vec();
    m.extend_from_slice(&Sha256::digest(body));
    m
}

fn set_seed_msg(s: &SettingSeed) -> Vec<u8> {
    let mut q = s.clone();
    q.signature.clear();
    hashed_msg(b"dirtblock-setseed/1", q.encode_to_vec())
}

fn set_msg(c: &SettingChange) -> Vec<u8> {
    let mut q = c.clone();
    q.signature.clear();
    hashed_msg(b"dirtblock-set/1", q.encode_to_vec())
}

pub fn sign_set_seed(key: &SecretKey, s: &mut SettingSeed) {
    s.host_key = key.public().as_bytes().to_vec();
    s.signature.clear();
    s.signature = key.sign(&set_seed_msg(s)).to_bytes().to_vec();
}

pub fn sign_set(key: &SecretKey, c: &mut SettingChange) {
    c.host_key = key.public().as_bytes().to_vec();
    c.signature.clear();
    c.signature = key.sign(&set_msg(c)).to_bytes().to_vec();
}

pub fn valid_set_seed(s: &SettingSeed) -> bool {
    !s.home_id.is_empty() && check(&s.host_key, &s.signature, &set_seed_msg(s))
}

pub fn valid_set(c: &SettingChange) -> bool {
    !c.settings.is_empty() && !c.home_id.is_empty() && check(&c.host_key, &c.signature, &set_msg(c))
}

pub fn valid_proposal(p: &OpProposal) -> bool {
    p.player.as_ref().is_some_and(|e| e.player_uuid.len() == 16) && check(&p.proposer_key, &p.signature, &proposal_msg(&subject(p)))
}

pub fn valid_seed(s: &OpSeed) -> bool {
    !s.home_id.is_empty() && check(&s.host_key, &s.signature, &seed_msg(s))
}

/// Whether `key` was ever a host key of `home`.
fn key_of(book: &HostBook, home: &str, key: &[u8]) -> bool {
    book.history().iter().any(|l| l.hosts.iter().any(|h| h.home_id == home && h.public_key == key))
}

#[derive(Clone, Debug, PartialEq)]
pub enum Status {
    Pending,
    Approved,
    Expired,
}

#[derive(Clone)]
pub struct Prop {
    pub proposal: OpProposal,
    pub stamp: Stamp,
    pub status: Status,
    /// Yes and no votes among those who may vote now, and the yes votes needed.
    pub yes: usize,
    pub no: usize,
    pub needed: usize,
}

impl Prop {
    pub fn name(&self) -> &str {
        self.proposal.player.as_ref().map(|e| e.player_name.as_str()).unwrap_or("?")
    }

    pub fn what(&self) -> String {
        if self.proposal.op {
            format!("make {} an op", self.name())
        } else {
            format!("take op from {}", self.name())
        }
    }

    pub fn tally(&self) -> String {
        format!("{} yes, {} no; {} yes needed", self.yes, self.no, self.needed)
    }
}

#[derive(Debug, PartialEq)]
pub enum Event {
    Proposed(Hash),
    Voted(Hash),
    Approved(Hash),
    /// The list itself changed.
    Changed,
    /// The whitelist changed.
    WhitelistChanged,
    /// A shared setting changed.
    SettingsChanged,
}

#[derive(Default)]
pub struct Ops {
    seeds: Vec<(Stamp, OpSeed)>,
    pub props: HashMap<Hash, Prop>,
    votes: Vec<(Stamp, Vote)>,
    /// The ops now, by player uuid.
    pub list: BTreeMap<Vec<u8>, OpEntry>,
    /// Homes whose seed counts.
    pub seeded: HashSet<String>,
    wl_seeds: Vec<(Stamp, WhitelistSeed)>,
    wl_changes: Vec<(Stamp, WhitelistChange)>,
    /// The shared whitelist now, by player uuid.
    pub whitelist: BTreeMap<Vec<u8>, OpEntry>,
    /// Homes whose whitelist seed counts.
    pub wl_seeded: HashSet<String>,
    set_seeds: Vec<(Stamp, SettingSeed)>,
    set_changes: Vec<(Stamp, SettingChange)>,
    /// The shared settings now (bans, game rules, ...). Unset keys (an empty value) are left out.
    pub settings: BTreeMap<String, String>,
    /// Homes whose settings seed counts.
    pub set_seeded: HashSet<String>,
}

enum Item<'a> {
    Seed(&'a OpSeed),
    Prop(&'a Hash),
    Vote(&'a Vote),
    WlSeed(&'a WhitelistSeed),
    Wl(&'a WhitelistChange),
    SetSeed(&'a SettingSeed),
    Set(&'a SettingChange),
}

impl Ops {
    pub fn has(&self, h: &Hash) -> bool {
        self.props.contains_key(h)
    }

    pub fn is_op(&self, uuid: &[u8]) -> bool {
        self.list.contains_key(uuid)
    }

    pub fn add_seed(&mut self, book: &HostBook, s: &Stamp, seed: OpSeed) -> Vec<Event> {
        if !valid_seed(&seed) || self.seeds.iter().any(|(t, _)| t == s) {
            return vec![];
        }
        self.seeds.push((s.clone(), seed));
        self.recompute(book)
    }

    pub fn add_proposal(&mut self, book: &HostBook, s: &Stamp, p: OpProposal, early: Vec<(Stamp, Vote)>) -> Vec<Event> {
        if !valid_proposal(&p) {
            return vec![];
        }
        let id = subject(&p);
        if self.props.contains_key(&id) {
            return vec![];
        }
        self.props.insert(id, Prop { proposal: p, stamp: s.clone(), status: Status::Pending, yes: 0, no: 0, needed: 0 });
        self.votes.extend(early);
        let mut out = vec![Event::Proposed(id)];
        out.extend(self.recompute(book));
        out
    }

    pub fn add_wl_seed(&mut self, book: &HostBook, s: &Stamp, seed: WhitelistSeed) -> Vec<Event> {
        if !valid_wl_seed(&seed) || self.wl_seeds.iter().any(|(t, _)| t == s) {
            return vec![];
        }
        self.wl_seeds.push((s.clone(), seed));
        self.recompute(book)
    }

    pub fn add_wl(&mut self, book: &HostBook, s: &Stamp, c: WhitelistChange) -> Vec<Event> {
        if !valid_wl(&c) || self.wl_changes.iter().any(|(t, _)| t == s) {
            return vec![];
        }
        self.wl_changes.push((s.clone(), c));
        self.recompute(book)
    }

    pub fn add_set_seed(&mut self, book: &HostBook, s: &Stamp, seed: SettingSeed) -> Vec<Event> {
        if !valid_set_seed(&seed) || self.set_seeds.iter().any(|(t, _)| t == s) {
            return vec![];
        }
        self.set_seeds.push((s.clone(), seed));
        self.recompute(book)
    }

    pub fn add_set(&mut self, book: &HostBook, s: &Stamp, c: SettingChange) -> Vec<Event> {
        if !valid_set(&c) || self.set_changes.iter().any(|(t, _)| t == s) {
            return vec![];
        }
        self.set_changes.push((s.clone(), c));
        self.recompute(book)
    }

    /// A vote naming one of our proposals. False if it names none (the caller keeps it waiting).
    pub fn add_vote(&mut self, book: &HostBook, s: &Stamp, v: Vote) -> Option<Vec<Event>> {
        let id = <Hash>::try_from(v.subject_sha256.as_slice()).ok()?;
        if !self.props.contains_key(&id) {
            return None;
        }
        if self.votes.iter().any(|(t, _)| t == s) {
            return Some(vec![]);
        }
        self.votes.push((s.clone(), v));
        let mut out = vec![Event::Voted(id)];
        out.extend(self.recompute(book));
        Some(out)
    }

    /// Replay seeds, proposals and votes in stamp order. Events for what changed.
    pub fn recompute(&mut self, book: &HostBook) -> Vec<Event> {
        let mut items: Vec<(&Stamp, Item)> = Vec::new();
        for (s, seed) in &self.seeds {
            items.push((s, Item::Seed(seed)));
        }
        for (h, p) in &self.props {
            items.push((&p.stamp, Item::Prop(h)));
        }
        for (s, v) in &self.votes {
            items.push((s, Item::Vote(v)));
        }
        for (s, x) in &self.wl_seeds {
            items.push((s, Item::WlSeed(x)));
        }
        for (s, c) in &self.wl_changes {
            items.push((s, Item::Wl(c)));
        }
        for (s, x) in &self.set_seeds {
            items.push((s, Item::SetSeed(x)));
        }
        for (s, c) in &self.set_changes {
            items.push((s, Item::Set(c)));
        }
        items.sort_by(|a, b| hlc::cmp(a.0, b.0));

        let mut list: BTreeMap<Vec<u8>, OpEntry> = BTreeMap::new();
        let mut seeded: HashSet<String> = HashSet::new();
        let mut status: HashMap<Hash, Status> = HashMap::new();
        let mut latest: HashMap<Hash, BTreeMap<Vec<u8>, bool>> = HashMap::new();
        let mut open: Vec<Hash> = Vec::new();
        let mut wl: BTreeMap<Vec<u8>, OpEntry> = BTreeMap::new();
        let mut wl_seeded: HashSet<String> = HashSet::new();
        // Every key ever decided, unset ones included (so a later seed does not bring back a pardoned ban).
        let mut set: BTreeMap<String, String> = BTreeMap::new();
        let mut set_seeded: HashSet<String> = HashSet::new();

        // Approve what has enough yes votes, in stamp order of the proposals, until nothing moves:
        // an approval changes who may vote on the others.
        fn settle(
            props: &HashMap<Hash, Prop>, list: &mut BTreeMap<Vec<u8>, OpEntry>, open: &mut Vec<Hash>,
            status: &mut HashMap<Hash, Status>, latest: &HashMap<Hash, BTreeMap<Vec<u8>, bool>>,
        ) {
            loop {
                let mut moved = false;
                for i in 0..open.len() {
                    let h = open[i];
                    let p = &props[&h].proposal;
                    let target = p.player.as_ref().unwrap();
                    let (yes, _, needed) = count(p, list, latest.get(&h));
                    // Dropping your own op needs nobody else.
                    let own = !p.op && p.by_uuid == target.player_uuid
                        && list.get(&target.player_uuid).is_some_and(|e| e.home_id == p.proposed_by);
                    if own || (needed > 0 && yes >= needed) {
                        if p.op {
                            let mut e = target.clone();
                            if e.home_id.is_empty() {
                                e.home_id = p.proposed_by.clone();
                            }
                            list.insert(e.player_uuid.clone(), e);
                        } else {
                            list.remove(&target.player_uuid);
                        }
                        status.insert(h, Status::Approved);
                        open.remove(i);
                        moved = true;
                        break;
                    }
                }
                if !moved {
                    return;
                }
            }
        }

        for (s, item) in items {
            // Expire what ran out before this moment.
            open.retain(|h| {
                if s.time_ms > self.props[h].proposal.expires_at {
                    status.insert(*h, Status::Expired);
                    false
                } else {
                    true
                }
            });
            match item {
                Item::Seed(seed) => {
                    if seeded.contains(&seed.home_id) || !key_of(book, &seed.home_id, &seed.host_key) {
                        continue;
                    }
                    seeded.insert(seed.home_id.clone());
                    for e in &seed.ops {
                        if e.player_uuid.len() == 16 && !list.contains_key(&e.player_uuid) {
                            let mut e = e.clone();
                            e.home_id = seed.home_id.clone();
                            list.insert(e.player_uuid.clone(), e);
                        }
                    }
                }
                Item::Prop(h) => {
                    let p = &self.props[h].proposal;
                    if !key_of(book, &p.proposed_by, &p.proposer_key) {
                        continue;
                    }
                    status.insert(*h, Status::Pending);
                    open.push(*h);
                }
                Item::Vote(v) => {
                    let Ok(h) = <Hash>::try_from(v.subject_sha256.as_slice()) else { continue };
                    if !open.contains(&h) {
                        continue;
                    }
                    // Cast for an op of the moment, by that op's home, while it is a host.
                    let ok = list.get(&v.player_uuid).is_some_and(|e| e.home_id == v.home_id)
                        && key_of(book, &v.home_id, &v.host_key)
                        && book.hosts_at(s).contains(&v.host_key);
                    if !ok {
                        continue;
                    }
                    latest.entry(h).or_default().insert(v.player_uuid.clone(), v.approve);
                }
                Item::WlSeed(seed) => {
                    if wl_seeded.contains(&seed.home_id) || !key_of(book, &seed.home_id, &seed.host_key) {
                        continue;
                    }
                    wl_seeded.insert(seed.home_id.clone());
                    for e in &seed.players {
                        if e.player_uuid.len() == 16 && !wl.contains_key(&e.player_uuid) {
                            wl.insert(e.player_uuid.clone(), e.clone());
                        }
                    }
                }
                Item::Wl(c) => {
                    // By a shared op of the moment (at any home) or that home's console, signed by
                    // that home while it is a host.
                    let ok = (c.by_uuid.is_empty() || list.contains_key(&c.by_uuid))
                        && key_of(book, &c.home_id, &c.host_key)
                        && book.hosts_at(s).contains(&c.host_key);
                    if !ok {
                        continue;
                    }
                    let e = c.player.as_ref().unwrap();
                    if c.on {
                        wl.insert(e.player_uuid.clone(), e.clone());
                    } else {
                        wl.remove(&e.player_uuid);
                    }
                }
                Item::SetSeed(seed) => {
                    if set_seeded.contains(&seed.home_id) || !key_of(book, &seed.home_id, &seed.host_key) {
                        continue;
                    }
                    set_seeded.insert(seed.home_id.clone());
                    for x in &seed.settings {
                        if !x.key.is_empty() && !set.contains_key(&x.key) {
                            set.insert(x.key.clone(), x.value.clone());
                        }
                    }
                }
                Item::Set(c) => {
                    let ok = (c.by_uuid.is_empty() || list.contains_key(&c.by_uuid))
                        && key_of(book, &c.home_id, &c.host_key)
                        && book.hosts_at(s).contains(&c.host_key);
                    if !ok {
                        continue;
                    }
                    for x in c.settings.iter().filter(|x| !x.key.is_empty()) {
                        set.insert(x.key.clone(), x.value.clone());
                    }
                }
            }
            settle(&self.props, &mut list, &mut open, &mut status, &latest);
        }
        let now = hlc::wall_ms();
        let mut out = Vec::new();
        for (h, p) in self.props.iter_mut() {
            let mut st = status.get(h).cloned().unwrap_or(Status::Pending);
            if st == Status::Pending && now > p.proposal.expires_at {
                st = Status::Expired;
            }
            if st == Status::Approved && p.status != Status::Approved {
                out.push(Event::Approved(*h));
            }
            let (yes, no, needed) = count(&p.proposal, &list, latest.get(h));
            p.status = st;
            (p.yes, p.no, p.needed) = (yes, no, needed);
        }
        if list != self.list {
            out.push(Event::Changed);
        }
        self.list = list;
        self.seeded = seeded;
        if wl != self.whitelist {
            out.push(Event::WhitelistChanged);
        }
        self.whitelist = wl;
        self.wl_seeded = wl_seeded;
        set.retain(|_, v| !v.is_empty());
        if set != self.settings {
            out.push(Event::SettingsChanged);
        }
        self.settings = set;
        self.set_seeded = set_seeded;
        out
    }

    pub fn find(&self, prefix: &str) -> Vec<Hash> {
        self.props.keys().filter(|h| crate::plugins::hex(&h[..]).starts_with(prefix)).copied().collect()
    }
}

/// Yes and no votes from those who may vote on it now, and the yes votes it needs.
fn count(p: &OpProposal, list: &BTreeMap<Vec<u8>, OpEntry>, votes: Option<&BTreeMap<Vec<u8>, bool>>) -> (usize, usize, usize) {
    let target = p.player.as_ref().map(|e| e.player_uuid.clone()).unwrap_or_default();
    let voters: Vec<&Vec<u8>> = list.keys().filter(|k| **k != target).collect();
    let needed = if voters.is_empty() { 0 } else { voters.len() / 2 + 1 };
    let (mut yes, mut no) = (0, 0);
    if let Some(votes) = votes {
        for k in &voters {
            match votes.get(*k) {
                Some(true) => yes += 1,
                Some(false) => no += 1,
                None => {}
            }
        }
    }
    (yes, no, needed)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pb::{Host, Setting};

    fn st(t: i64, home: &str) -> Stamp {
        Stamp { time_ms: t, counter: 0, home_id: home.into() }
    }
    fn uuid(n: u8) -> Vec<u8> {
        vec![n; 16]
    }
    fn entry(n: u8, home: &str) -> OpEntry {
        OpEntry { player_uuid: uuid(n), player_name: format!("p{n}"), home_id: home.into() }
    }
    struct W {
        keys: Vec<SecretKey>,
        book: HostBook,
        ops: Ops,
        t: i64,
    }
    fn world() -> W {
        let keys: Vec<SecretKey> = (0..2).map(|i| SecretKey::from_bytes(&[i as u8 + 1; 32])).collect();
        let hosts = keys.iter().enumerate().map(|(i, k)| Host { home_id: format!("h{i}"), public_key: k.public().as_bytes().to_vec(), addrs: vec![] }).collect();
        W { keys, book: HostBook::genesis(hosts), ops: Ops::default(), t: hlc::wall_ms() }
    }
    impl W {
        fn seed(&mut self, home: usize, ops: Vec<OpEntry>) -> Vec<Event> {
            let mut s = OpSeed { home_id: format!("h{home}"), ops, ..Default::default() };
            sign_seed(&self.keys[home], &mut s);
            self.t += 1;
            let stamp = st(self.t, &format!("h{home}"));
            self.ops.add_seed(&self.book, &stamp, s)
        }
        fn propose(&mut self, home: usize, target: OpEntry, op: bool, by: u8) -> Hash {
            let mut p = OpProposal {
                player: Some(target), op, proposed_by: format!("h{home}"), by_uuid: uuid(by), by_name: format!("p{by}"),
                expires_at: self.t + 1_000_000, nonce: vec![self.t as u8], ..Default::default()
            };
            sign_proposal(&self.keys[home], &mut p);
            self.t += 1;
            let stamp = st(self.t, &format!("h{home}"));
            self.ops.add_proposal(&self.book, &stamp, p.clone(), vec![]);
            subject(&p)
        }
        fn vote(&mut self, home: usize, id: &Hash, player: u8, yes: bool) -> Vec<Event> {
            let mut v = Vote { subject_sha256: id.to_vec(), home_id: format!("h{home}"), approve: yes, player_uuid: uuid(player), ..Default::default() };
            crate::plugins::sign_vote(&self.keys[home], &mut v);
            self.t += 1;
            let stamp = st(self.t, &format!("h{home}"));
            self.ops.add_vote(&self.book, &stamp, v).unwrap()
        }
    }

    impl W {
        fn wl_seed(&mut self, home: usize, players: Vec<OpEntry>) {
            let mut s = WhitelistSeed { home_id: format!("h{home}"), players, ..Default::default() };
            sign_wl_seed(&self.keys[home], &mut s);
            self.t += 1;
            let stamp = st(self.t, &format!("h{home}"));
            self.ops.add_wl_seed(&self.book, &stamp, s);
        }
        fn wl(&mut self, home: usize, target: u8, on: bool, by: Option<u8>) -> Vec<Event> {
            let mut c = WhitelistChange {
                player: Some(entry(target, "")), on, home_id: format!("h{home}"),
                by_uuid: by.map(uuid).unwrap_or_default(), nonce: vec![self.t as u8], ..Default::default()
            };
            sign_wl(&self.keys[home], &mut c);
            self.t += 1;
            let stamp = st(self.t, &format!("h{home}"));
            self.ops.add_wl(&self.book, &stamp, c)
        }
        fn wl_has(&self, n: u8) -> bool {
            self.ops.whitelist.contains_key(&uuid(n))
        }
        fn set_seed(&mut self, home: usize, kv: &[(&str, &str)]) {
            let settings = kv.iter().map(|(k, v)| Setting { key: k.to_string(), value: v.to_string() }).collect();
            let mut s = SettingSeed { home_id: format!("h{home}"), settings, ..Default::default() };
            sign_set_seed(&self.keys[home], &mut s);
            self.t += 1;
            let stamp = st(self.t, &format!("h{home}"));
            self.ops.add_set_seed(&self.book, &stamp, s);
        }
        fn set(&mut self, home: usize, k: &str, v: &str, by: Option<u8>) -> Vec<Event> {
            let mut c = SettingChange {
                settings: vec![Setting { key: k.into(), value: v.into() }], home_id: format!("h{home}"),
                by_uuid: by.map(uuid).unwrap_or_default(), nonce: vec![self.t as u8], ..Default::default()
            };
            sign_set(&self.keys[home], &mut c);
            self.t += 1;
            let stamp = st(self.t, &format!("h{home}"));
            self.ops.add_set(&self.book, &stamp, c)
        }
        fn get(&self, k: &str) -> Option<&str> {
            self.ops.settings.get(k).map(|s| s.as_str())
        }
    }

    #[test]
    fn the_first_homes_settings_win_and_ops_or_consoles_change_them_everywhere() {
        let mut w = world();
        w.seed(0, vec![entry(1, "h0")]);
        w.set_seed(0, &[("difficulty", "easy"), ("gamerule:world:keepInventory", "true"), ("ban:aa", "x\tgrief")]);
        w.set_seed(1, &[("difficulty", "hard"), ("gamerule:world:doFireTick", "false"), ("ban:bb", "y\tspam")]);
        assert_eq!(w.get("difficulty"), Some("easy"), "the first home's value wins");
        assert_eq!(w.get("gamerule:world:doFireTick"), Some("false"), "keys only the second home has join");
        assert!(w.get("ban:aa").is_some() && w.get("ban:bb").is_some(), "both homes' bans join");
        assert!(w.set(1, "difficulty", "hard", Some(1)).contains(&Event::SettingsChanged), "an op changes it from any home");
        assert_eq!(w.get("difficulty"), Some("hard"));
        w.set(0, "difficulty", "peaceful", Some(5));
        assert_eq!(w.get("difficulty"), Some("hard"), "a non-op cannot");
        w.set(1, "ban:aa", "", None);
        assert_eq!(w.get("ban:aa"), None, "a console pardon unsets it");
    }

    #[test]
    fn a_pardon_is_not_undone_by_a_later_homes_seed() {
        let mut w = world();
        w.set_seed(0, &[("ban:aa", "x\tgrief")]);
        w.set(0, "ban:aa", "", None);
        w.set_seed(1, &[("ban:aa", "x\tgrief")]);
        assert_eq!(w.get("ban:aa"), None);
    }

    #[test]
    fn whitelist_seeds_join_and_ops_or_consoles_change_it_everywhere() {
        let mut w = world();
        w.seed(0, vec![entry(1, "h0")]);
        w.wl_seed(0, vec![entry(5, "")]);
        w.wl_seed(1, vec![entry(6, "")]);
        w.wl_seed(1, vec![entry(9, "")]);
        assert!(w.wl_has(5) && w.wl_has(6) && !w.wl_has(9), "each home's first whitelist joins the list");
        // An op playing at h1 may add at h1, though h0 seeded them.
        assert!(w.wl(1, 7, true, Some(1)).contains(&Event::WhitelistChanged));
        assert!(w.wl_has(7));
        // Not an op: nothing.
        w.wl(0, 8, true, Some(5));
        assert!(!w.wl_has(8));
        // A console may.
        w.wl(1, 5, false, None);
        assert!(!w.wl_has(5));
    }

    #[test]
    fn a_whitelist_change_by_someone_who_is_no_longer_op_does_not_count() {
        let mut w = world();
        w.seed(0, vec![entry(1, "h0")]);
        w.wl_seed(0, vec![]);
        let id = w.propose(0, entry(1, "h0"), false, 1);
        assert!(w.ops.props[&id].status == Status::Approved);
        w.wl(0, 7, true, Some(1));
        assert!(!w.wl_has(7));
    }

    #[test]
    fn seeds_start_the_list_and_only_the_first_per_home_counts() {
        let mut w = world();
        assert_eq!(w.seed(0, vec![entry(1, "x")]), vec![Event::Changed]);
        w.seed(1, vec![entry(2, "h1")]);
        w.seed(0, vec![entry(9, "h0")]);
        assert_eq!(w.ops.list.keys().cloned().collect::<Vec<_>>(), vec![uuid(1), uuid(2)]);
        assert_eq!(w.ops.list[&uuid(1)].home_id, "h0", "an op plays at the home that seeded them");
    }

    #[test]
    fn a_new_op_needs_more_than_half_of_the_ops() {
        let mut w = world();
        w.seed(0, vec![entry(1, "h0")]);
        w.seed(1, vec![entry(2, "h1"), entry(3, "h1")]);
        let id = w.propose(0, entry(7, "h0"), true, 1);
        w.vote(0, &id, 1, true);
        assert!(!w.ops.is_op(&uuid(7)), "1 of 3 is not enough");
        // A home cannot vote for an op who plays elsewhere.
        w.vote(0, &id, 2, true);
        assert!(!w.ops.is_op(&uuid(7)));
        let ev = w.vote(1, &id, 2, true);
        assert!(ev.contains(&Event::Approved(id)) && ev.contains(&Event::Changed));
        assert!(w.ops.is_op(&uuid(7)));
        assert_eq!(w.ops.list[&uuid(7)].home_id, "h0");
    }

    #[test]
    fn a_non_op_cannot_vote_and_a_deopped_player_does_not_vote_on_it() {
        let mut w = world();
        w.seed(0, vec![entry(1, "h0")]);
        w.seed(1, vec![entry(2, "h1")]);
        let id = w.propose(1, entry(1, "h0"), false, 2);
        w.vote(0, &id, 5, true); // not an op
        assert!(w.ops.is_op(&uuid(1)));
        assert_eq!(w.ops.props[&id].needed, 1, "only p2 votes on deopping p1");
        w.vote(1, &id, 2, true);
        assert!(!w.ops.is_op(&uuid(1)));
    }

    #[test]
    fn dropping_your_own_op_needs_no_vote() {
        let mut w = world();
        w.seed(0, vec![entry(1, "h0"), entry(4, "h0")]);
        w.seed(1, vec![entry(2, "h1")]);
        w.propose(0, entry(4, "h0"), false, 4);
        assert!(!w.ops.is_op(&uuid(4)));
    }

    #[test]
    fn arrival_order_does_not_matter() {
        let mut w = world();
        w.seed(0, vec![entry(1, "h0")]);
        w.seed(1, vec![entry(2, "h1")]);
        let id = w.propose(0, entry(7, "h0"), true, 1);
        w.vote(0, &id, 1, true);
        w.vote(1, &id, 2, true);
        assert!(w.ops.is_op(&uuid(7)));
        // The same changes, the proposal and seeds last.
        let mut o = Ops::default();
        let (seeds, props, votes) = (w.ops.seeds.clone(), w.ops.props.clone(), w.ops.votes.clone());
        for (s, v) in &votes {
            assert!(o.add_vote(&w.book, s, v.clone()).is_none());
        }
        for (_, p) in props {
            o.add_proposal(&w.book, &p.stamp, p.proposal, votes.clone());
        }
        for (s, x) in seeds {
            o.add_seed(&w.book, &s, x);
        }
        assert_eq!(o.list, w.ops.list);
    }

    #[test]
    fn votes_after_expiry_do_not_count() {
        let mut w = world();
        w.seed(0, vec![entry(1, "h0")]);
        w.seed(1, vec![entry(2, "h1")]);
        let id = w.propose(0, entry(7, "h0"), true, 1);
        w.vote(0, &id, 1, true);
        w.t += 2_000_000;
        w.vote(1, &id, 2, true);
        assert!(!w.ops.is_op(&uuid(7)));
    }
}

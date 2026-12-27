//! The host list: the homes that may link, send changes and vote.
//!
//! - Version 1 comes from each home's config (itself plus `peers`). Every later version is a
//!   proposal in the change log that more than half of the hosts on the list before it approved.
//! - A list's hash covers its version, the previous list's hash and the sorted keys, so every home
//!   names the same list the same way. Home names and addresses are only hints.
//! - A host backs only one new list at a time: its yes counts for the first open proposal it said
//!   yes to, until that one expires or it says no to it.
//! - Each home saves the approved lists (`hosts.pb`); a joining home is sent them all, so it counts
//!   old plugin votes against the hosts of their day, as everyone else does.
//! - Invites: a host records the hash of a secret in the log; the code holds the secret. A home
//!   that shows the secret may wait at any host while the hosts vote on a list that adds it.

use crate::hlc;
use crate::pb::{Host, HostHistory, HostList, Invite, Stamp, Vote};
use anyhow::{Context, Result};
use iroh::{PublicKey, SecretKey, Signature};
use prost::Message;
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};
use std::path::Path;

pub type Hash = [u8; 32];

pub const EXPIRY_MS: i64 = 7 * 24 * 3600 * 1000;
pub const INVITE_MS: i64 = 24 * 3600 * 1000;
pub const SECRET_LEN: usize = 10;

pub fn list_hash(l: &HostList) -> Hash {
    let mut keys: Vec<&[u8]> = l.hosts.iter().map(|h| h.public_key.as_slice()).collect();
    keys.sort();
    let mut d = Sha256::new_with_prefix(b"dirtblock-hosts/1");
    d.update(l.version.to_be_bytes());
    d.update((l.previous_sha256.len() as u32).to_be_bytes());
    d.update(&l.previous_sha256);
    for k in keys {
        d.update(k);
    }
    d.finalize().into()
}

fn list_msg(l: &HostList) -> Vec<u8> {
    let mut m = b"dirtblock-hostlist/1".to_vec();
    m.extend_from_slice(&list_hash(l));
    m.extend_from_slice(&l.expires_at.to_be_bytes());
    m.extend_from_slice(&l.invite_sha256);
    m
}

fn invite_msg(i: &Invite) -> Vec<u8> {
    let mut m = b"dirtblock-invite/1".to_vec();
    m.extend_from_slice(&i.secret_sha256);
    m.extend_from_slice(&i.expires_at.to_be_bytes());
    m
}

pub fn sign_list(key: &SecretKey, l: &mut HostList) {
    l.proposer_key = key.public().as_bytes().to_vec();
    l.signature = key.sign(&list_msg(l)).to_bytes().to_vec();
}

pub fn sign_invite(key: &SecretKey, i: &mut Invite) {
    i.by_key = key.public().as_bytes().to_vec();
    i.signature = key.sign(&invite_msg(i)).to_bytes().to_vec();
}

pub fn check(key_bytes: &[u8], sig: &[u8], msg: &[u8]) -> bool {
    let (Ok(k), Ok(s)) = (<[u8; 32]>::try_from(key_bytes), <[u8; 64]>::try_from(sig)) else { return false };
    let Ok(k) = PublicKey::from_bytes(&k) else { return false };
    k.verify(msg, &Signature::from_bytes(&s)).is_ok()
}

/// Well formed and signed by the key it names (whether that key is a host is checked when counting).
pub fn valid_list(l: &HostList) -> bool {
    let keys: HashSet<&[u8]> = l.hosts.iter().map(|h| h.public_key.as_slice()).collect();
    l.version >= 2 && !l.hosts.is_empty() && keys.len() == l.hosts.len()
        && l.hosts.iter().all(|h| h.public_key.len() == 32)
        && check(&l.proposer_key, &l.signature, &list_msg(l))
}

pub fn valid_invite(i: &Invite) -> bool {
    i.secret_sha256.len() == 32 && check(&i.by_key, &i.signature, &invite_msg(i))
}

pub fn secret_hash(secret: &[u8]) -> Hash {
    Sha256::digest(secret).into()
}

pub fn short(h: &[u8]) -> String {
    h.iter().take(4).map(|b| format!("{b:02x}")).collect()
}

/// How to show a host: its home name if known, else the start of its key.
pub fn name(h: &Host) -> String {
    if h.home_id.is_empty() { format!("key {}", short(&h.public_key)) } else { h.home_id.clone() }
}

#[derive(Clone, Debug, PartialEq)]
pub enum Status {
    Pending,
    Approved,
    Rejected,
    Expired,
    /// Another list was approved at its version, or it answers an invite used already.
    Dead,
}

#[derive(Clone)]
pub struct Entry {
    pub list: HostList,
    pub stamp: Stamp,
    pub votes: Vec<(Stamp, Vote)>,
}

pub struct HostBook {
    /// Approved lists, oldest first; each but the first has `approved_at` set.
    history: Vec<HostList>,
    keysets: Vec<HashSet<Vec<u8>>>,
    approved: HashSet<Hash>,
    pub proposals: HashMap<Hash, Entry>,
    pub invites: HashMap<Hash, (Stamp, Invite)>,
}

impl HostBook {
    /// Version 1: the given hosts.
    pub fn genesis(hosts: Vec<Host>) -> Self {
        let l = HostList { version: 1, hosts, ..Default::default() };
        Self::from_history(vec![l])
    }

    pub fn from_history(history: Vec<HostList>) -> Self {
        let mut b = Self { history: Vec::new(), keysets: Vec::new(), approved: HashSet::new(), proposals: HashMap::new(), invites: HashMap::new() };
        for l in history {
            b.push(l);
        }
        b
    }

    fn push(&mut self, l: HostList) {
        self.approved.insert(list_hash(&l));
        self.keysets.push(l.hosts.iter().map(|h| h.public_key.clone()).collect());
        self.history.push(l);
    }

    pub fn history(&self) -> &[HostList] {
        &self.history
    }

    pub fn current(&self) -> &HostList {
        self.history.last().unwrap()
    }

    pub fn version(&self) -> u64 {
        self.current().version
    }

    pub fn current_keys(&self) -> &HashSet<Vec<u8>> {
        self.keysets.last().unwrap()
    }

    pub fn is_host(&self, key: &[u8]) -> bool {
        self.current_keys().contains(key)
    }

    /// The hosts in charge at a moment: the last list approved at or before it.
    pub fn hosts_at(&self, s: &Stamp) -> &HashSet<Vec<u8>> {
        for (i, l) in self.history.iter().enumerate().rev() {
            match &l.approved_at {
                Some(a) if hlc::cmp(a, s) == std::cmp::Ordering::Greater => continue,
                _ => return &self.keysets[i],
            }
        }
        &self.keysets[0]
    }

    pub fn majority(&self) -> usize {
        self.current_keys().len() / 2 + 1
    }

    /// Fill in a host's home name or addresses learned from a link (hints only, not hashed).
    pub fn learn(&mut self, key: &[u8], home_id: &str, addrs: &[String]) -> bool {
        let mut changed = false;
        for l in self.history.iter_mut() {
            for h in l.hosts.iter_mut().filter(|h| h.public_key == key) {
                if h.home_id.is_empty() && !home_id.is_empty() {
                    h.home_id = home_id.to_string();
                    changed = true;
                }
                if h.addrs.is_empty() && !addrs.is_empty() {
                    h.addrs = addrs.to_vec();
                    changed = true;
                }
            }
        }
        changed
    }

    pub fn add_invite(&mut self, stamp: &Stamp, i: Invite) {
        if let Ok(h) = <Hash>::try_from(i.secret_sha256.as_slice()) {
            self.invites.entry(h).or_insert((stamp.clone(), i));
        }
    }

    /// An invite that may still be used, with the proposal already made for it (if any).
    pub fn usable_invite(&self, h: &Hash, now: i64) -> Result<(&Invite, Option<&Entry>), String> {
        let Some((s, inv)) = self.invites.get(h) else {
            return Err("That invite is not known here (mistyped, or not arrived yet).".into());
        };
        if now > inv.expires_at {
            return Err("That invite has expired; ask for a new one.".into());
        }
        if !self.hosts_at(s).contains(&inv.by_key) {
            return Err("That invite was made by a home that was not a host.".into());
        }
        Ok((inv, self.invite_proposal(h)))
    }

    /// The proposal that answers an invite: the earliest one stamped.
    pub fn invite_proposal(&self, h: &Hash) -> Option<&Entry> {
        self.proposals.values().filter(|e| e.list.invite_sha256 == h[..]).min_by(|a, b| hlc::cmp(&a.stamp, &b.stamp))
    }

    pub fn add_proposal(&mut self, stamp: &Stamp, l: HostList) -> Option<Hash> {
        let id = list_hash(&l);
        if self.proposals.contains_key(&id) {
            return None;
        }
        self.proposals.insert(id, Entry { list: l, stamp: stamp.clone(), votes: Vec::new() });
        Some(id)
    }

    /// False if the vote is a repeat.
    pub fn add_vote(&mut self, id: &Hash, stamp: &Stamp, v: Vote) -> bool {
        let Some(e) = self.proposals.get_mut(id) else { return false };
        if e.votes.iter().any(|(s, _)| s == stamp) {
            return false;
        }
        e.votes.push((stamp.clone(), v));
        true
    }

    /// Proposals that may be approved next.
    fn candidates(&self) -> Vec<Hash> {
        let cur = self.current();
        let prev = list_hash(cur);
        let keys = self.current_keys();
        self.proposals
            .iter()
            .filter(|(id, e)| {
                let l = &e.list;
                if l.version != cur.version + 1 || l.previous_sha256 != prev[..] || !keys.contains(&l.proposer_key) {
                    return false;
                }
                if l.invite_sha256.is_empty() {
                    return true;
                }
                let Ok(ih) = <Hash>::try_from(l.invite_sha256.as_slice()) else { return false };
                let Some((is, inv)) = self.invites.get(&ih) else { return false };
                e.stamp.time_ms <= inv.expires_at
                    && self.hosts_at(is).contains(&inv.by_key)
                    && self.invite_proposal(&ih).is_some_and(|first| list_hash(&first.list) == **id)
            })
            .map(|(id, _)| *id)
            .collect()
    }

    /// Replay the candidates' votes in stamp order: which list each current host backs at the end,
    /// and the first list (with the stamp) that more than half of them backed.
    fn replay(&self, cands: &[Hash]) -> (HashMap<Vec<u8>, Hash>, Option<(Hash, Stamp)>) {
        let keys = self.current_keys();
        let majority = self.majority();
        let mut votes: Vec<(&Stamp, &Vote, Hash)> = Vec::new();
        for id in cands {
            for (s, v) in &self.proposals[id].votes {
                if keys.contains(&v.host_key) {
                    votes.push((s, v, *id));
                }
            }
        }
        votes.sort_by(|a, b| hlc::cmp(a.0, b.0));
        let mut backs: HashMap<Vec<u8>, Hash> = HashMap::new();
        for (s, v, id) in votes {
            let open = |h: &Hash| s.time_ms <= self.proposals[h].list.expires_at;
            if !open(&id) {
                continue;
            }
            match backs.get(&v.host_key) {
                Some(cur) if *cur != id && open(cur) => {
                    // Backs another open list: a yes here does not count; a no changes nothing.
                }
                _ => {
                    if v.approve {
                        backs.insert(v.host_key.clone(), id);
                    } else if backs.get(&v.host_key) == Some(&id) {
                        backs.remove(&v.host_key);
                    }
                }
            }
            if v.approve && backs.values().filter(|h| **h == id).count() >= majority {
                return (backs, Some((id, s.clone())));
            }
        }
        let now = hlc::wall_ms();
        backs.retain(|_, h| self.proposals[h].list.expires_at >= now);
        (backs, None)
    }

    /// Approve whatever has enough votes now. Returns the hashes of lists approved, in order.
    ///
    /// The lists since the last one whose proposal is not known here (the first list, or one
    /// loaded from a saved file) are worked out again from all the votes known, so a vote that
    /// arrives late with an earlier stamp can change which list won: every home ends with the same
    /// lists once it has every vote. A list is never dropped for want of votes not arrived yet:
    /// when the new count only stops short of the lists already approved, those stay.
    pub fn recount(&mut self) -> Vec<Hash> {
        let base = self.history.iter().rposition(|l| !self.proposals.contains_key(&list_hash(l))).unwrap_or(0);
        let old: Vec<HostList> = self.history.drain(base + 1..).collect();
        self.keysets.truncate(base + 1);
        self.approved = self.history.iter().map(list_hash).collect();
        let mut new = Vec::new();
        loop {
            let cands = self.candidates();
            let (_, won) = self.replay(&cands);
            let Some((id, at)) = won else { break };
            let mut l = self.proposals[&id].list.clone();
            l.approved_at = Some(at);
            l.signature.clear();
            self.push(l);
            new.push(id);
        }
        let old_ids: Vec<Hash> = old.iter().map(list_hash).collect();
        let same = new.iter().zip(&old_ids).take_while(|(a, b)| a == b).count();
        if same == new.len() {
            // Nothing new, or a shorter count (votes still to come): keep what was approved.
            for l in old.into_iter().skip(same) {
                self.push(l);
            }
            return Vec::new();
        }
        if same < old_ids.len() {
            tracing::warn!(version = self.history[base + 1 + same].version, "a late vote changed which host list won; the lists after it are worked out again");
        }
        new.split_off(same)
    }

    /// The list a host's yes backs now, if any.
    pub fn backing(&self, key: &[u8]) -> Option<Hash> {
        self.replay(&self.candidates()).0.get(key).copied()
    }

    /// (yes, no) among current hosts for a proposal.
    pub fn tally(&self, id: &Hash) -> (usize, usize) {
        let cands = self.candidates();
        let (backs, _) = self.replay(&cands);
        let yes = backs.values().filter(|h| *h == id).count();
        let keys = self.current_keys();
        let mut latest: HashMap<&[u8], bool> = HashMap::new();
        if let Some(e) = self.proposals.get(id) {
            let mut vs: Vec<&(Stamp, Vote)> = e.votes.iter().collect();
            vs.sort_by(|a, b| hlc::cmp(&a.0, &b.0));
            for (_, v) in vs {
                if keys.contains(&v.host_key) {
                    latest.insert(&v.host_key, v.approve);
                }
            }
        }
        (yes, latest.values().filter(|a| !**a).count())
    }

    pub fn status(&self, id: &Hash) -> Status {
        if self.approved.contains(id) {
            return Status::Approved;
        }
        let Some(e) = self.proposals.get(id) else { return Status::Dead };
        if !self.candidates().contains(id) {
            return if e.list.version <= self.version() + 1 { Status::Dead } else { Status::Pending };
        }
        if hlc::wall_ms() > e.list.expires_at {
            return Status::Expired;
        }
        let (_, no) = self.tally(id);
        if self.current_keys().len() - no < self.majority() { Status::Rejected } else { Status::Pending }
    }

    /// The proposal hashes starting with a hex prefix.
    pub fn find(&self, prefix: &str) -> Vec<Hash> {
        self.proposals.keys().filter(|k| crate::plugins::hex(&k[..]).starts_with(prefix)).copied().collect()
    }
}

pub fn save(dir: &Path, history: &[HostList]) -> Result<()> {
    let bytes = HostHistory { lists: history.to_vec() }.encode_to_vec();
    let tmp = dir.join("hosts.pb.tmp");
    std::fs::write(&tmp, bytes)?;
    std::fs::rename(&tmp, dir.join("hosts.pb"))?;
    Ok(())
}

pub fn load(dir: &Path) -> Result<Option<Vec<HostList>>> {
    match std::fs::read(dir.join("hosts.pb")) {
        Ok(b) => {
            let h = HostHistory::decode(b.as_slice()).context("hosts.pb is damaged")?;
            anyhow::ensure!(!h.lists.is_empty(), "hosts.pb is empty");
            Ok(Some(h.lists))
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e.into()),
    }
}

// ---- Invite codes ----
//
// Bytes: [2][secret 10] then up to 3 hosts: [key 32][n][n × (family 4|6, ip 4|16, port 2)], in a
// base32 alphabet with no look-alike letters, so it can be read aloud or typed.

const ALPHABET: &[u8; 32] = b"abcdefghijkmnpqrstuvwxyz23456789";

fn b32(bytes: &[u8]) -> String {
    let mut out = String::new();
    let (mut acc, mut bits) = (0u32, 0);
    for &b in bytes {
        acc = (acc << 8) | b as u32;
        bits += 8;
        while bits >= 5 {
            bits -= 5;
            out.push(ALPHABET[((acc >> bits) & 31) as usize] as char);
        }
    }
    if bits > 0 {
        out.push(ALPHABET[((acc << (5 - bits)) & 31) as usize] as char);
    }
    out
}

fn unb32(s: &str) -> Option<Vec<u8>> {
    let mut out = Vec::new();
    let (mut acc, mut bits) = (0u32, 0);
    for c in s.trim().chars().filter(|c| !c.is_whitespace() && *c != '-') {
        let c = c.to_ascii_lowercase();
        let v = ALPHABET.iter().position(|a| *a as char == c)? as u32;
        acc = (acc << 5) | v;
        bits += 5;
        if bits >= 8 {
            bits -= 8;
            out.push((acc >> bits) as u8);
        }
    }
    Some(out)
}

#[derive(Debug, Clone, PartialEq)]
pub struct Code {
    pub secret: Vec<u8>,
    /// Hosts to ask, the inviter first, with addresses to dial them at.
    pub hosts: Vec<(PublicKey, Vec<std::net::SocketAddr>)>,
}

pub fn encode_code(c: &Code) -> String {
    let mut b = vec![2u8];
    b.extend_from_slice(&c.secret);
    for (k, addrs) in c.hosts.iter().take(3) {
        b.extend_from_slice(k.as_bytes());
        // One address of each family at most, IPv4 first, to keep the code short.
        let v4 = addrs.iter().find(|a| a.is_ipv4());
        let v6 = addrs.iter().find(|a| a.is_ipv6());
        let pick: Vec<_> = v4.into_iter().chain(v6).collect();
        b.push(pick.len() as u8);
        for a in pick {
            match a {
                std::net::SocketAddr::V4(a) => {
                    b.push(4);
                    b.extend_from_slice(&a.ip().octets());
                }
                std::net::SocketAddr::V6(a) => {
                    b.push(6);
                    b.extend_from_slice(&a.ip().octets());
                }
            }
            b.extend_from_slice(&a.port().to_be_bytes());
        }
    }
    b32(&b)
}

/// Reads version 2 codes (each address tagged 4 or 6) and the older version 1 (IPv4 only).
pub fn decode_code(s: &str) -> Option<Code> {
    let b = unb32(s)?;
    let ver = *b.first()?;
    if !(ver == 1 || ver == 2) || b.len() < 1 + SECRET_LEN + 33 {
        return None;
    }
    let secret = b[1..1 + SECRET_LEN].to_vec();
    let mut i = 1 + SECRET_LEN;
    let mut hosts = Vec::new();
    while i + 33 <= b.len() {
        let k = PublicKey::from_bytes(&b[i..i + 32].try_into().ok()?).ok()?;
        let n = b[i + 32] as usize;
        i += 33;
        let mut addrs = Vec::new();
        for _ in 0..n {
            let fam = if ver == 1 { 4 } else { let f = *b.get(i)?; i += 1; f };
            let ip: std::net::IpAddr = match fam {
                4 => {
                    let a: [u8; 4] = b.get(i..i + 4)?.try_into().ok()?;
                    i += 4;
                    a.into()
                }
                6 => {
                    let a: [u8; 16] = b.get(i..i + 16)?.try_into().ok()?;
                    i += 16;
                    a.into()
                }
                _ => return None,
            };
            let p = b.get(i..i + 2)?;
            i += 2;
            addrs.push(std::net::SocketAddr::new(ip, u16::from_be_bytes([p[0], p[1]])));
        }
        hosts.push((k, addrs));
    }
    (!hosts.is_empty()).then_some(Code { secret, hosts })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn st(t: i64, home: &str) -> Stamp {
        Stamp { time_ms: t, counter: 0, home_id: home.into() }
    }

    fn host(k: &SecretKey, name: &str) -> Host {
        Host { home_id: name.into(), public_key: k.public().as_bytes().to_vec(), addrs: vec![] }
    }

    fn propose(book: &HostBook, by: &SecretKey, hosts: Vec<Host>, now: i64) -> HostList {
        let cur = book.current();
        let mut l = HostList {
            version: cur.version + 1,
            hosts,
            previous_sha256: list_hash(cur).to_vec(),
            expires_at: now + EXPIRY_MS,
            ..Default::default()
        };
        sign_list(by, &mut l);
        l
    }

    fn vote(k: &SecretKey, id: &Hash, yes: bool) -> Vote {
        let mut v = Vote { subject_sha256: id.to_vec(), approve: yes, player_uuid: vec![1; 16], ..Default::default() };
        crate::plugins::sign_vote(k, &mut v);
        v
    }

    #[test]
    fn majority_adds_a_host_and_one_list_at_a_time() {
        let t = hlc::wall_ms();
        let keys: Vec<SecretKey> = (0..4).map(|_| SecretKey::generate()).collect();
        let mut book = HostBook::genesis(keys[..3].iter().enumerate().map(|(i, k)| host(k, &format!("h{i}"))).collect());
        let mut with = book.current().hosts.clone();
        with.push(host(&keys[3], "new"));
        let a = propose(&book, &keys[0], with.clone(), t);
        let aid = book.add_proposal(&st(t, "h0"), a.clone()).unwrap();
        // A rival list at the same version, without h2
        let b = propose(&book, &keys[1], with[..2].to_vec(), t);
        let bid = book.add_proposal(&st(t, "h1"), b).unwrap();
        book.add_vote(&aid, &st(t + 1, "h0"), vote(&keys[0], &aid, true));
        book.add_vote(&bid, &st(t + 2, "h1"), vote(&keys[1], &bid, true));
        // h0 also says yes to b, but it backs a already: does not count
        book.add_vote(&bid, &st(t + 3, "h0"), vote(&keys[0], &bid, true));
        assert!(book.recount().is_empty());
        assert_eq!(book.tally(&bid), (1, 0));
        // h2 backs a: approved
        book.add_vote(&aid, &st(t + 4, "h2"), vote(&keys[2], &aid, true));
        assert_eq!(book.recount(), vec![aid]);
        assert_eq!(book.version(), 2);
        assert!(book.is_host(keys[3].public().as_bytes()));
        assert_eq!(book.status(&bid), Status::Dead);
        // Before the deciding vote the old hosts were in charge; after it, the new ones.
        assert!(!book.hosts_at(&st(t + 3, "x")).contains(&keys[3].public().as_bytes().to_vec()));
        assert!(book.hosts_at(&st(t + 5, "x")).contains(&keys[3].public().as_bytes().to_vec()));
    }

    #[test]
    fn saying_no_frees_a_hosts_yes() {
        let t = hlc::wall_ms();
        let keys: Vec<SecretKey> = (0..3).map(|_| SecretKey::generate()).collect();
        let mut book = HostBook::genesis(keys.iter().enumerate().map(|(i, k)| host(k, &format!("h{i}"))).collect());
        let all = book.current().hosts.clone();
        let a = propose(&book, &keys[0], all[..2].to_vec(), t);
        let aid = book.add_proposal(&st(t, "h0"), a).unwrap();
        let b = propose(&book, &keys[1], vec![all[0].clone(), all[2].clone()], t);
        let bid = book.add_proposal(&st(t, "h1"), b).unwrap();
        book.add_vote(&aid, &st(t + 1, "h0"), vote(&keys[0], &aid, true));
        book.add_vote(&bid, &st(t + 2, "h1"), vote(&keys[1], &bid, true));
        book.add_vote(&aid, &st(t + 3, "h0"), vote(&keys[0], &aid, false));
        book.add_vote(&bid, &st(t + 4, "h0"), vote(&keys[0], &bid, true));
        assert_eq!(book.recount(), vec![bid]);
    }

    #[test]
    fn same_result_in_any_order() {
        let t = hlc::wall_ms();
        let keys: Vec<SecretKey> = (0..3).map(|_| SecretKey::generate()).collect();
        let genesis: Vec<Host> = keys[..2].iter().enumerate().map(|(i, k)| host(k, &format!("h{i}"))).collect();
        let mut book = HostBook::genesis(genesis.clone());
        let mut with = genesis.clone();
        with.push(host(&keys[2], "c"));
        let l = propose(&book, &keys[0], with, t);
        let id = list_hash(&l);
        let v0 = vote(&keys[0], &id, true);
        let v1 = vote(&keys[1], &id, true);
        // Votes first: they wait in the caller (Registry) normally; here, add the list late.
        let mut other = HostBook::genesis(genesis);
        other.add_proposal(&st(t, "h0"), l.clone());
        other.add_vote(&id, &st(t + 2, "h1"), v1.clone());
        other.add_vote(&id, &st(t + 1, "h0"), v0.clone());
        book.add_proposal(&st(t, "h0"), l);
        book.add_vote(&id, &st(t + 1, "h0"), v0);
        book.add_vote(&id, &st(t + 2, "h1"), v1);
        assert_eq!(book.recount(), other.recount());
        assert_eq!(list_hash(book.current()), list_hash(other.current()));
    }

    #[test]
    fn a_late_earlier_vote_changes_the_winner() {
        // Three hosts, two lists open at once. h0 and h1 back A first (stamps 2, 3), but h1's vote
        // for B at stamp 1 reaches this home late: with it, h1 backs B, so A has one yes, and
        // h2's yes for B (stamp 4) makes B the winner.
        let t = hlc::wall_ms();
        let keys: Vec<SecretKey> = (0..4).map(|_| SecretKey::generate()).collect();
        let genesis: Vec<Host> = keys[..3].iter().enumerate().map(|(i, k)| host(k, &format!("h{i}"))).collect();
        let mut book = HostBook::genesis(genesis.clone());
        let mut with_a = genesis.clone();
        with_a.push(host(&keys[3], "a"));
        let la = propose(&book, &keys[0], with_a, t);
        let lb = propose(&book, &keys[1], genesis[..2].to_vec(), t);
        let (a, b) = (list_hash(&la), list_hash(&lb));
        book.add_proposal(&st(t, "h0"), la);
        book.add_proposal(&st(t, "h1"), lb);
        book.add_vote(&a, &st(t + 2, "h0"), vote(&keys[0], &a, true));
        book.add_vote(&a, &st(t + 3, "h1"), vote(&keys[1], &a, true));
        assert_eq!(book.recount(), vec![a]);
        book.add_vote(&b, &st(t + 4, "h2"), vote(&keys[2], &b, true));
        assert!(book.recount().is_empty(), "B is not next to the approved A");
        book.add_vote(&b, &st(t + 1, "h1"), vote(&keys[1], &b, true));
        assert_eq!(book.recount(), vec![b], "the late vote makes B the winner");
        assert_eq!(list_hash(book.current()), b);
        assert_eq!(book.history().len(), 2);
        assert!(matches!(book.status(&a), Status::Dead));
    }

    #[test]
    fn a_saved_list_is_not_dropped_while_votes_are_missing() {
        let t = hlc::wall_ms();
        let keys: Vec<SecretKey> = (0..3).map(|_| SecretKey::generate()).collect();
        let genesis: Vec<Host> = keys[..2].iter().enumerate().map(|(i, k)| host(k, &format!("h{i}"))).collect();
        let mut book = HostBook::genesis(genesis.clone());
        let mut with = genesis.clone();
        with.push(host(&keys[2], "c"));
        let l = propose(&book, &keys[0], with, t);
        let id = list_hash(&l);
        book.add_proposal(&st(t, "h0"), l.clone());
        book.add_vote(&id, &st(t + 1, "h0"), vote(&keys[0], &id, true));
        book.add_vote(&id, &st(t + 2, "h1"), vote(&keys[1], &id, true));
        assert_eq!(book.recount(), vec![id]);
        // Restart: the saved lists come back first, then the log replays the proposal, then its votes.
        let mut again = HostBook::from_history(book.history().to_vec());
        again.add_proposal(&st(t, "h0"), l);
        assert!(again.recount().is_empty());
        assert_eq!(list_hash(again.current()), id);
        again.add_vote(&id, &st(t + 1, "h0"), vote(&keys[0], &id, true));
        assert!(again.recount().is_empty());
        assert_eq!(again.history().len(), 2);
    }

    #[test]
    fn invites_are_used_once() {
        let t = hlc::wall_ms();
        let keys: Vec<SecretKey> = (0..4).map(|_| SecretKey::generate()).collect();
        let mut book = HostBook::genesis(keys[..2].iter().enumerate().map(|(i, k)| host(k, &format!("h{i}"))).collect());
        let secret = [7u8; SECRET_LEN];
        let ih = secret_hash(&secret);
        let mut inv = Invite { secret_sha256: ih.to_vec(), expires_at: t + INVITE_MS, ..Default::default() };
        sign_invite(&keys[0], &mut inv);
        assert!(valid_invite(&inv));
        book.add_invite(&st(t, "h0"), inv);
        let mk = |book: &HostBook, who: &SecretKey, at: i64| {
            let mut hs = book.current().hosts.clone();
            hs.push(host(who, "j"));
            let mut l = propose(book, &keys[0], hs, at);
            l.invite_sha256 = ih.to_vec();
            sign_list(&keys[0], &mut l);
            l
        };
        let a = mk(&book, &keys[2], t);
        let b = mk(&book, &keys[3], t);
        let aid = book.add_proposal(&st(t + 1, "h0"), a).unwrap();
        let bid = book.add_proposal(&st(t + 2, "h1"), b).unwrap();
        assert!(book.usable_invite(&ih, t).unwrap().1.is_some_and(|e| list_hash(&e.list) == aid));
        for k in &keys[..2] {
            book.add_vote(&bid, &st(t + 3, "x"), vote(k, &bid, true));
        }
        assert!(book.recount().is_empty(), "a second use of the invite is not approved");
        book.add_vote(&aid, &st(t + 4, "h0"), vote(&keys[0], &aid, false));
        for (i, k) in keys[..2].iter().enumerate() {
            book.add_vote(&aid, &st(t + 5 + i as i64, "x"), vote(k, &aid, true));
        }
        assert_eq!(book.recount(), vec![aid]);
    }

    #[test]
    fn codes_round_trip() {
        let keys: Vec<SecretKey> = (0..3).map(|_| SecretKey::generate()).collect();
        let c = Code {
            secret: vec![9; SECRET_LEN],
            hosts: vec![
                (keys[0].public(), vec!["10.0.0.5:40101".parse().unwrap()]),
                (keys[1].public(), vec![]),
                (keys[2].public(), vec!["192.168.1.9:7".parse().unwrap()]),
            ],
        };
        let s = encode_code(&c);
        assert!(s.len() < 200, "{} chars", s.len());
        assert_eq!(decode_code(&s), Some(c.clone()));
        assert_eq!(decode_code(&s.to_uppercase()), Some(c));
        assert_eq!(decode_code("hello"), None);
    }

    #[test]
    fn codes_carry_ipv6() {
        let k = SecretKey::generate();
        let c = Code {
            secret: vec![3; SECRET_LEN],
            hosts: vec![(k.public(), vec!["10.0.0.5:40101".parse().unwrap(), "[2001:db8::7]:40101".parse().unwrap()])],
        };
        assert_eq!(decode_code(&encode_code(&c)), Some(c));
        let only6 = Code { secret: vec![3; SECRET_LEN], hosts: vec![(k.public(), vec!["[fd00::1]:9".parse().unwrap()])] };
        assert_eq!(decode_code(&encode_code(&only6)), Some(only6));
        // A version 1 code (IPv4 only, no family byte) still reads.
        let mut v1 = vec![1u8];
        v1.extend_from_slice(&[3; SECRET_LEN]);
        v1.extend_from_slice(k.public().as_bytes());
        v1.extend_from_slice(&[1, 10, 0, 0, 5, 0x9c, 0xa5]);
        let d = decode_code(&b32(&v1)).unwrap();
        assert_eq!(d.hosts[0].1, vec!["10.0.0.5:40101".parse::<std::net::SocketAddr>().unwrap()]);
    }
}

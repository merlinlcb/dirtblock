//! Player homes and protected areas, worked out from the change log the same way at every home.
//!
//! Player homes: the first record made for a player wins (earliest stamp), so if two homes
//! register the same new player during a split, the earlier one keeps them. A moved record
//! (/reregister) replaces it, and of several moves the latest wins.
//!
//! Areas: claims are taken in stamp order. A home's claim replaces its own earlier area; a claim
//! that overlaps another home's area is void (the earlier claim wins); a release removes it.
//! Areas of homes that are no longer hosts are released.

use crate::hlc;
use crate::pb::{Claim, PlayerHome, Stamp};
use iroh::SecretKey;
use std::collections::{BTreeMap, HashMap};

fn home_msg(r: &PlayerHome) -> Vec<u8> {
    let mut m = b"dirtblock-playerhome/1".to_vec();
    m.extend_from_slice(&r.player_uuid);
    m.push(0);
    m.extend_from_slice(r.home_id.as_bytes());
    m.push(r.moved as u8);
    m
}

fn claim_msg(c: &Claim) -> Vec<u8> {
    let mut m = b"dirtblock-claim/1".to_vec();
    m.extend_from_slice(c.home_id.as_bytes());
    m.push(0);
    m.extend_from_slice(c.dimension.as_bytes());
    m.push(0);
    for v in [c.x1, c.z1, c.x2, c.z2] {
        m.extend_from_slice(&v.to_be_bytes());
    }
    m.push(c.release as u8);
    m
}

pub fn sign_home(key: &SecretKey, r: &mut PlayerHome) {
    r.home_key = key.public().as_bytes().to_vec();
    r.signature = key.sign(&home_msg(r)).to_bytes().to_vec();
}

pub fn sign_claim(key: &SecretKey, c: &mut Claim) {
    c.home_key = key.public().as_bytes().to_vec();
    c.signature = key.sign(&claim_msg(c)).to_bytes().to_vec();
}

pub fn valid_home(r: &PlayerHome) -> bool {
    r.player_uuid.len() == 16 && !r.home_id.is_empty() && crate::hosts::check(&r.home_key, &r.signature, &home_msg(r))
}

pub fn valid_claim(c: &Claim) -> bool {
    (c.release || (c.x1 <= c.x2 && c.z1 <= c.z2 && !c.dimension.is_empty()))
        && crate::hosts::check(&c.home_key, &c.signature, &claim_msg(c))
}

#[derive(Clone, Debug, PartialEq)]
pub struct Area {
    pub home_id: String,
    pub home_key: Vec<u8>,
    pub dimension: String,
    pub x1: i32,
    pub z1: i32,
    pub x2: i32,
    pub z2: i32,
}

impl Area {
    fn overlaps(&self, o: &Area) -> bool {
        self.dimension == o.dimension && self.x1 <= o.x2 && o.x1 <= self.x2 && self.z1 <= o.z2 && o.z1 <= self.z2
    }
}

#[derive(Default)]
pub struct Land {
    /// Every record per player, as they arrived.
    records: HashMap<Vec<u8>, Vec<(Stamp, PlayerHome)>>,
    claims: Vec<(Stamp, Claim)>,
}

fn earlier(a: &Stamp, b: &Stamp) -> bool {
    hlc::cmp(a, b) == std::cmp::Ordering::Less
}

impl Land {
    /// Returns true if the player's home changed.
    pub fn add_home(&mut self, stamp: &Stamp, r: PlayerHome) -> bool {
        let before = self.home_of(&r.player_uuid).map(|h| h.home_key.clone());
        let v = self.records.entry(r.player_uuid.clone()).or_default();
        if v.iter().any(|(s, _)| s == stamp) {
            return false;
        }
        let uuid = r.player_uuid.clone();
        v.push((stamp.clone(), r));
        self.home_of(&uuid).map(|h| h.home_key.clone()) != before
    }

    /// The record that decides the player's home.
    pub fn home_of(&self, uuid: &[u8]) -> Option<&PlayerHome> {
        let v = self.records.get(uuid)?;
        let latest_move = v.iter().filter(|(_, r)| r.moved).reduce(|a, b| if earlier(&a.0, &b.0) { b } else { a });
        if let Some((_, r)) = latest_move {
            return Some(r);
        }
        v.iter().reduce(|a, b| if earlier(&b.0, &a.0) { b } else { a }).map(|(_, r)| r)
    }

    pub fn homes(&self) -> Vec<PlayerHome> {
        let mut out: Vec<PlayerHome> = self.records.keys().filter_map(|u| self.home_of(u).cloned()).collect();
        out.sort_by(|a, b| a.player_uuid.cmp(&b.player_uuid));
        out
    }

    pub fn add_claim(&mut self, stamp: &Stamp, c: Claim) {
        if !self.claims.iter().any(|(s, _)| s == stamp) {
            self.claims.push((stamp.clone(), c));
        }
    }

    /// The areas in force, given the keys of the current hosts.
    pub fn areas(&self, hosts: &[Vec<u8>]) -> Vec<Area> {
        let mut sorted: Vec<&(Stamp, Claim)> = self.claims.iter().collect();
        sorted.sort_by(|a, b| hlc::cmp(&a.0, &b.0));
        let mut by_home: BTreeMap<Vec<u8>, Area> = BTreeMap::new();
        for (_, c) in sorted {
            if c.release {
                by_home.remove(&c.home_key);
                continue;
            }
            let a = Area { home_id: c.home_id.clone(), home_key: c.home_key.clone(), dimension: c.dimension.clone(), x1: c.x1, z1: c.z1, x2: c.x2, z2: c.z2 };
            if by_home.iter().any(|(k, o)| *k != c.home_key && o.overlaps(&a)) {
                continue;
            }
            by_home.insert(c.home_key.clone(), a);
        }
        let mut out: Vec<Area> = by_home.into_values().filter(|a| hosts.contains(&a.home_key)).collect();
        out.sort_by(|a, b| a.home_id.cmp(&b.home_id));
        out
    }

    /// Would this claim by `key` be void right now (overlaps another home's area)?
    pub fn clash(&self, hosts: &[Vec<u8>], key: &[u8], dimension: &str, x1: i32, z1: i32, x2: i32, z2: i32) -> Option<String> {
        let a = Area { home_id: String::new(), home_key: key.to_vec(), dimension: dimension.into(), x1, z1, x2, z2 };
        self.areas(hosts).into_iter().find(|o| o.home_key != key && o.overlaps(&a)).map(|o| o.home_id)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn st(t: i64, h: &str) -> Stamp {
        Stamp { time_ms: t, counter: 0, home_id: h.into() }
    }
    fn key(n: u8) -> SecretKey {
        SecretKey::from_bytes(&[n; 32])
    }
    fn rec(k: &SecretKey, home: &str, uuid: u8, moved: bool) -> PlayerHome {
        let mut r = PlayerHome { player_uuid: vec![uuid; 16], home_id: home.into(), moved, ..Default::default() };
        sign_home(k, &mut r);
        r
    }
    fn claim(k: &SecretKey, home: &str, x1: i32, x2: i32, release: bool) -> Claim {
        let mut c = Claim { home_id: home.into(), dimension: "minecraft:overworld".into(), x1, z1: 0, x2, z2: 10, release, ..Default::default() };
        sign_claim(k, &mut c);
        c
    }

    #[test]
    fn records_are_signed() {
        let r = rec(&key(1), "a", 7, false);
        assert!(valid_home(&r));
        let mut bad = r.clone();
        bad.home_id = "b".into();
        assert!(!valid_home(&bad));
        let c = claim(&key(1), "a", 0, 10, false);
        assert!(valid_claim(&c));
        let mut bad = c.clone();
        bad.x2 = 99;
        assert!(!valid_claim(&bad));
    }

    #[test]
    fn earliest_first_record_wins_then_latest_move_in_any_order() {
        let (a, b, c) = (key(1), key(2), key(3));
        let events = vec![
            (st(20, "b"), rec(&b, "b", 7, false)),
            (st(10, "a"), rec(&a, "a", 7, false)), // the earlier first join wins over b's
            (st(40, "c"), rec(&c, "c", 7, true)),
            (st(30, "b"), rec(&b, "b", 7, true)), // a move, but c's later move wins
        ];
        for order in [vec![0, 1, 2, 3], vec![3, 2, 1, 0], vec![2, 0, 3, 1]] {
            let mut l = Land::default();
            let mut steps = vec![];
            for i in &order {
                l.add_home(&events[*i].0, events[*i].1.clone());
                steps.push(l.home_of(&[7; 16]).unwrap().home_id.clone());
            }
            assert_eq!(steps.last().unwrap(), "c", "order {order:?}");
        }
        let mut l = Land::default();
        assert!(l.add_home(&events[0].0, events[0].1.clone()));
        assert!(l.add_home(&events[1].0, events[1].1.clone())); // b -> a
        assert!(!l.add_home(&events[1].0, events[1].1.clone())); // the same record again
        assert_eq!(l.home_of(&[7; 16]).unwrap().home_id, "a");
    }

    #[test]
    fn the_earlier_claim_wins_and_unhosted_homes_lose_theirs() {
        let (a, b) = (key(1), key(2));
        let hosts = vec![a.public().as_bytes().to_vec(), b.public().as_bytes().to_vec()];
        let mut l = Land::default();
        l.add_claim(&st(20, "b"), claim(&b, "b", 5, 15, false)); // overlaps a's earlier claim: void
        l.add_claim(&st(10, "a"), claim(&a, "a", 0, 10, false));
        let ar = l.areas(&hosts);
        assert_eq!(ar.len(), 1);
        assert_eq!(ar[0].home_id, "a");
        assert_eq!(l.clash(&hosts, b.public().as_bytes(), "minecraft:overworld", 8, 0, 9, 1).as_deref(), Some("a"));
        assert_eq!(l.clash(&hosts, a.public().as_bytes(), "minecraft:overworld", 8, 0, 9, 1), None);
        // b claims elsewhere; a moves its own area
        l.add_claim(&st(30, "b"), claim(&b, "b", 50, 60, false));
        l.add_claim(&st(40, "a"), claim(&a, "a", 100, 110, false));
        let ar = l.areas(&hosts);
        assert_eq!(ar.iter().map(|x| (x.home_id.as_str(), x.x1)).collect::<Vec<_>>(), vec![("a", 100), ("b", 50)]);
        // a releases; b is unhosted
        l.add_claim(&st(50, "a"), claim(&a, "a", 0, 0, true));
        assert_eq!(l.areas(&hosts).len(), 1);
        assert_eq!(l.areas(&hosts[..1]).len(), 0);
    }
}

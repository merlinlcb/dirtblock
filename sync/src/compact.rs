//! Trimming the change log (docs/compaction.md, option A): a change that a later change to the
//! same thing replaced is dead weight once every home holds both. It is not removed but turned
//! into a stub (same stamp and number, no body), so every home's "have up to seq N" still adds up.
//!
//! What may go:
//! - a block change whose next change at that block is another block change (not sign text or
//!   chest contents, which need the block that was there to land on);
//! - sign text with newer sign text at the same block;
//! - a player save with a newer save of the same player.
//!
//! Container changes are differences, and governance (hosts, votes, proposals, invites, claims,
//! homes) is signed history: those always stay.

use crate::pb::{change::Body, Change};
use std::collections::{HashMap, HashSet};

#[derive(Clone, Copy, PartialEq)]
enum Kind {
    Block,
    Other,
}

type Pos = (String, i32, i32, i32);
type Id = (String, u64);

/// The changes to trim, given every change oldest first by stamp, and `held(home, seq)`: whether
/// every home that counts holds that change.
pub fn plan(changes: &[Change], held: impl Fn(&str, u64) -> bool) -> HashSet<Id> {
    let mut at: HashMap<Pos, (Kind, Id)> = HashMap::new();
    let mut signs: HashMap<Pos, Id> = HashMap::new();
    let mut saves: HashMap<Vec<u8>, Id> = HashMap::new();
    let mut trim = HashSet::new();
    let both = |a: &Id, b: &Id| held(&a.0, a.1) && held(&b.0, b.1);
    for c in changes {
        let Some(s) = &c.stamp else { continue };
        let id: Id = (s.home_id.clone(), c.home_seq);
        match &c.body {
            Some(Body::Block(b)) => {
                let pos = (b.dimension.clone(), b.x, b.y, b.z);
                if let Some((Kind::Block, prev)) = at.get(&pos) {
                    if both(prev, &id) {
                        trim.insert(prev.clone());
                    }
                }
                at.insert(pos, (Kind::Block, id));
            }
            Some(Body::Sign(t)) => {
                let pos = (t.dimension.clone(), t.x, t.y, t.z);
                if let Some(prev) = signs.get(&pos) {
                    if both(prev, &id) {
                        trim.insert(prev.clone());
                    }
                }
                signs.insert(pos.clone(), id.clone());
                at.insert(pos, (Kind::Other, id));
            }
            Some(Body::Container(k)) => {
                for k in std::iter::once(k).chain(k.also.iter()) {
                    at.insert((k.dimension.clone(), k.x, k.y, k.z), (Kind::Other, id.clone()));
                }
            }
            Some(Body::Player(_)) if !c.player_id.is_empty() => {
                if let Some(prev) = saves.get(&c.player_id) {
                    if both(prev, &id) {
                        trim.insert(prev.clone());
                    }
                }
                saves.insert(c.player_id.clone(), id);
            }
            _ => {}
        }
    }
    trim
}

/// What a trimmed change becomes.
pub fn stub(c: &Change) -> Change {
    Change { stamp: c.stamp.clone(), home_seq: c.home_seq, player_id: Vec::new(), body: None }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pb::{BlockChange, ContainerChange, PlayerSave, SignText, Stamp};

    fn c(home: &str, seq: u64, body: Body) -> Change {
        Change { stamp: Some(Stamp { time_ms: seq as i64, counter: 0, home_id: home.into() }), home_seq: seq, player_id: vec![], body: Some(body) }
    }
    fn block(x: i32, state: &str) -> Body {
        Body::Block(BlockChange { dimension: "o".into(), x, new_state: state.into(), ..Default::default() })
    }
    fn sign(x: i32) -> Body {
        Body::Sign(SignText { dimension: "o".into(), x, ..Default::default() })
    }
    fn chest(x: i32) -> Body {
        Body::Container(ContainerChange { dimension: "o".into(), x, ..Default::default() })
    }

    #[test]
    fn later_block_replaces_earlier() {
        let all = vec![c("a", 1, block(0, "stone")), c("b", 2, block(0, "air")), c("a", 3, block(0, "dirt")), c("a", 4, block(1, "dirt"))];
        let t = plan(&all, |_, _| true);
        assert_eq!(t, HashSet::from([("a".into(), 1), ("b".into(), 2)]));
    }

    #[test]
    fn only_what_every_home_holds() {
        let all = vec![c("a", 1, block(0, "stone")), c("a", 2, block(0, "air"))];
        assert!(plan(&all, |_, seq| seq < 2).is_empty()); // the later one is not everywhere yet
    }

    #[test]
    fn a_block_under_sign_text_or_chest_contents_stays() {
        // Placed, written on, then changed again: the placing must stay for the text to land.
        let all = vec![c("a", 1, block(0, "sign")), c("a", 2, sign(0)), c("a", 3, block(0, "sign[waterlogged]")),
                       c("a", 4, block(5, "chest")), c("a", 5, chest(5)), c("a", 6, block(5, "chest[type=left]"))];
        assert!(plan(&all, |_, _| true).is_empty());
    }

    #[test]
    fn newer_sign_text_and_saves_replace_older() {
        let mut s1 = c("a", 3, Body::Player(PlayerSave::default()));
        s1.player_id = vec![7; 16];
        let mut s2 = c("b", 4, Body::Player(PlayerSave::default()));
        s2.player_id = vec![7; 16];
        let all = vec![c("a", 1, sign(0)), c("b", 2, sign(0)), s1, s2];
        assert_eq!(plan(&all, |_, _| true), HashSet::from([("a".into(), 1), ("a".into(), 3)]));
    }

    #[test]
    fn containers_are_never_trimmed() {
        let all = vec![c("a", 1, chest(0)), c("a", 2, chest(0))];
        assert!(plan(&all, |_, _| true).is_empty());
    }
}

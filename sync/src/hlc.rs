//! Hybrid logical clock: wall time in ms plus a counter, so a home whose clock is a little
//! off still orders changes after anything it has already seen.

use crate::pb::Stamp;
use std::time::{SystemTime, UNIX_EPOCH};

pub struct Hlc {
    home_id: String,
    time_ms: i64,
    counter: u32,
}

/// How far ahead of our clock a remote stamp may be before we warn (spec: 5-minute test).
pub const SKEW_WARN_MS: i64 = 60_000;

fn wall_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

impl Hlc {
    pub fn new(home_id: String) -> Self {
        Self { home_id, time_ms: 0, counter: 0 }
    }

    /// Stamp for a change made here.
    pub fn now(&mut self) -> Stamp {
        let wall = wall_ms();
        if wall > self.time_ms {
            self.time_ms = wall;
            self.counter = 0;
        } else {
            self.counter += 1;
        }
        Stamp { time_ms: self.time_ms, counter: self.counter, home_id: self.home_id.clone() }
    }

    /// Fold in a stamp received from another home. Returns how far ahead of our wall clock it was.
    pub fn observe(&mut self, s: &Stamp) -> i64 {
        let wall = wall_ms();
        let max = wall.max(self.time_ms).max(s.time_ms);
        if max == self.time_ms && max == s.time_ms {
            self.counter = self.counter.max(s.counter) + 1;
        } else if max == self.time_ms {
            self.counter += 1;
        } else if max == s.time_ms {
            self.counter = s.counter + 1;
        } else {
            self.counter = 0;
        }
        self.time_ms = max;
        s.time_ms - wall
    }
}

/// Total order used to settle clashes: time, then counter, then home id.
#[allow(dead_code)] // Used by the clash rules in stage 2.
pub fn cmp(a: &Stamp, b: &Stamp) -> std::cmp::Ordering {
    (a.time_ms, a.counter, &a.home_id).cmp(&(b.time_ms, b.counter, &b.home_id))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn local_stamps_increase() {
        let mut h = Hlc::new("a".into());
        let s1 = h.now();
        let s2 = h.now();
        assert_eq!(cmp(&s1, &s2), std::cmp::Ordering::Less);
    }

    #[test]
    fn remote_future_stamp_pulls_clock_forward() {
        let mut h = Hlc::new("a".into());
        let future = Stamp { time_ms: wall_ms() + 300_000, counter: 7, home_id: "b".into() };
        let skew = h.observe(&future);
        assert!(skew > SKEW_WARN_MS);
        let next = h.now();
        assert_eq!(cmp(&future, &next), std::cmp::Ordering::Less);
    }
}

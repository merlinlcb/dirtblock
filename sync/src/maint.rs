//! Maintenance mode: a home that hears from no other home checks its own internet.
//!
//! | Other homes        | Own internet | What the home does                                   |
//! |--------------------|--------------|------------------------------------------------------|
//! | at least one heard | any          | plays normally                                       |
//! | none               | down         | freezes the world (maintenance mode)                 |
//! | none               | working      | plays on (the others are probably down), warns ops   |
//!
//! Homes that said goodbye are shut down, not cut off: if every missing host did, the home plays
//! on without a warning. A frozen home unfreezes once a link is back and that home has sent
//! everything it had (its CaughtUp), so missed changes land before play resumes, or after a
//! minute of steady contact if that backlog is still coming.
//!
//! The same loop compares clocks: each Have carries the sender's clock, and a home whose clock is
//! more than a minute off from the others is told so (stamps still order changes the same way
//! everywhere, so copies match either way; a wrong clock only skews which change wins a clash).

use crate::hub::Hub;
use std::net::SocketAddr;
use std::time::Duration;
use tokio::time::Instant;

/// How long each internet check address gets to answer.
const CHECK_TIMEOUT: Duration = Duration::from_secs(3);
/// With the internet working and nobody reachable, how often to look again.
const RECHECK: Duration = Duration::from_secs(30);

/// Frozen, linked and hearing from another home that is still sending its backlog: unfreeze anyway
/// after this long.
const CATCH_UP_WAIT: Duration = Duration::from_secs(60);

/// Warn when clocks differ by more than this; say "agree again" below half of it.
const CLOCK_WARN_MS: i64 = crate::hlc::SKEW_WARN_MS;
/// While a clock stays wrong, how often to say so again.
const CLOCK_REPEAT: Duration = Duration::from_secs(600);

pub async fn run(hub: Hub, pause_after: Duration, checks: Vec<String>) {
    let mut tick = tokio::time::interval(Duration::from_secs(1));
    let mut warned = false;
    let mut said_off = false;
    let mut next_check = Instant::now();
    let mut clock = ClockWatch::default();
    let mut n: u64 = 0;
    // While frozen: since when another home has been linked and heard without a break.
    let mut heard_since: Option<Instant> = None;
    loop {
        tick.tick().await;
        n += 1;
        hub.refresh_areas();
        if n % 5 == 0 {
            if let Some(line) = clock.update(&hub.clocks(), Instant::now()) {
                tracing::warn!("{line}");
                hub.note(vec![line]);
            }
        }
        let c = hub.contact();
        let quiet = Duration::from_millis(c.quiet_ms.max(0) as u64);
        let heard = c.linked > 0 && quiet < pause_after;
        if !heard {
            heard_since = None;
        }
        if c.others == 0 || heard {
            if hub.paused() {
                if c.others == 0 {
                    hub.set_paused(false, "only host", vec!["This home is the only host now; the world runs again.".into()]);
                } else if c.caught_up > 0 {
                    hub.set_paused(false, "contact back", vec!["Contact with the other homes is back and missed changes are in; the world runs again.".into()]);
                } else if heard_since.get_or_insert_with(Instant::now).elapsed() >= CATCH_UP_WAIT {
                    // A big backlog can take far longer than anyone should wait frozen.
                    hub.set_paused(false, "contact back, still catching up", vec![
                        "Contact with the other homes is back; missed changes are still arriving. The world runs again.".into(),
                    ]);
                }
                continue;
            }
            if warned || said_off {
                if c.others > 0 {
                    hub.note(vec!["Contact with the other homes is back.".into()]);
                }
                warned = false;
                said_off = false;
            }
            next_check = Instant::now();
            continue;
        }
        if quiet < pause_after {
            continue; // links are up but quiet for a moment, or just dropped: wait
        }
        if c.rest_off && !hub.paused() {
            if !said_off {
                said_off = true;
                hub.note(vec!["Every other home has shut down normally; this home plays on alone.".into()]);
            }
            continue;
        }
        if Instant::now() < next_check {
            continue;
        }
        let up = internet_up(&checks).await;
        next_check = Instant::now() + if up { RECHECK } else { Duration::ZERO };
        if up {
            if hub.paused() {
                hub.set_paused(false, "internet back, homes away", vec![
                    "This home's internet works again but no other home answers; they are probably down. The world runs again.".into(),
                ]);
            }
            if !warned {
                warned = true;
                tracing::warn!("no other home answers, but this home's internet works");
                hub.note(vec![
                    "No other home answers, but this home's internet works: the others are probably down. Playing on; check on the other hosts.".into(),
                ]);
            }
        } else if !hub.paused() {
            hub.set_paused(true, "no contact, internet down", vec![
                "Connection lost: no other home answers and this home's internet is down. The world is frozen until contact is back.".into(),
            ]);
        }
    }
}

/// True if any of the addresses accepts a TCP connection.
async fn internet_up(checks: &[String]) -> bool {
    let mut set = tokio::task::JoinSet::new();
    for a in checks.iter().filter_map(|a| a.parse::<SocketAddr>().ok()) {
        set.spawn(async move { matches!(tokio::time::timeout(CHECK_TIMEOUT, tokio::net::TcpStream::connect(a)).await, Ok(Ok(_))) });
    }
    while let Some(r) = set.join_next().await {
        if r.unwrap_or(false) {
            return true;
        }
    }
    false
}

/// What the clocks say, from each linked home's clock minus ours.
#[derive(Debug, PartialEq)]
pub enum Clocks {
    Agree,
    /// Only one other home to compare with, and the two differ: either could be wrong.
    Pair(String, i64),
    /// This home's clock is off from the others by this much (positive: ahead).
    Ours(i64),
    /// These homes' clocks are off from the rest (positive: ahead).
    Theirs(Vec<(String, i64)>),
}

impl Clocks {
    fn key(&self) -> String {
        match self {
            Clocks::Agree => String::new(),
            Clocks::Pair(h, _) => format!("pair {h}"),
            Clocks::Ours(_) => "ours".into(),
            Clocks::Theirs(v) => format!("theirs {}", v.iter().map(|(h, _)| h.as_str()).collect::<Vec<_>>().join(",")),
        }
    }
}

/// `limit` in ms; the middle clock of all homes (this one included) is taken as right.
pub fn judge(clocks: &[(String, i64)], limit: i64) -> Clocks {
    match clocks {
        [] => Clocks::Agree,
        [(h, d)] => if d.abs() > limit { Clocks::Pair(h.clone(), *d) } else { Clocks::Agree },
        _ => {
            let mut all: Vec<i64> = clocks.iter().map(|(_, d)| *d).chain([0]).collect();
            all.sort();
            let mid = all[all.len() / 2];
            if mid.abs() > limit {
                return Clocks::Ours(-mid);
            }
            let mut off: Vec<(String, i64)> = clocks.iter().filter(|(_, d)| (d - mid).abs() > limit).map(|(h, d)| (h.clone(), d - mid)).collect();
            off.sort();
            if off.is_empty() { Clocks::Agree } else { Clocks::Theirs(off) }
        }
    }
}

fn amount(ms: i64) -> String {
    let s = ms.abs() / 1000;
    if s >= 120 { format!("about {} minutes", (s + 30) / 60) } else { format!("{s} seconds") }
}

fn ahead(ms: i64) -> &'static str {
    if ms > 0 { "ahead of" } else { "behind" }
}

/// Says something when the verdict changes, and repeats a warning now and then.
#[derive(Default)]
struct ClockWatch {
    said: String,
    next: Option<Instant>,
}

impl ClockWatch {
    fn update(&mut self, clocks: &[(String, i64)], now: Instant) -> Option<String> {
        let mut v = judge(clocks, CLOCK_WARN_MS);
        // Hysteresis: once warned, keep warning until the clocks are within half the limit.
        if v == Clocks::Agree && !self.said.is_empty() && judge(clocks, CLOCK_WARN_MS / 2) != Clocks::Agree {
            v = judge(clocks, CLOCK_WARN_MS / 2);
        }
        let key = v.key();
        let due = self.next.is_some_and(|t| now >= t);
        if key == self.said && !due {
            return None;
        }
        let first = key != self.said;
        self.said = key;
        self.next = if v == Clocks::Agree { None } else { Some(now + CLOCK_REPEAT) };
        let fix = "set it to network time (NTP)";
        Some(match v {
            Clocks::Agree if first => "The homes' clocks agree again.".into(),
            Clocks::Agree => return None,
            Clocks::Pair(h, d) => format!(
                "This home's clock and {h}'s differ by {} (theirs is {} ours); one of them is wrong: check both and {fix}.",
                amount(d), ahead(d)
            ),
            Clocks::Ours(d) => format!(
                "This home's clock is {} {} the other homes': {fix}. Shared changes still match, but its changes win or lose clashes unfairly until then.",
                amount(d), ahead(d)
            ),
            Clocks::Theirs(v) => format!(
                "Clock off at {}: their hosts should {fix}.",
                v.iter().map(|(h, d)| format!("{h} ({} {} the rest)", amount(*d), ahead(*d))).collect::<Vec<_>>().join(", ")
            ),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn c(v: &[(&str, i64)]) -> Vec<(String, i64)> {
        v.iter().map(|(h, d)| (h.to_string(), *d)).collect()
    }

    #[test]
    fn the_odd_clock_out_is_named() {
        let lim = 60_000;
        assert_eq!(judge(&c(&[]), lim), Clocks::Agree);
        assert_eq!(judge(&c(&[("b", 2_000)]), lim), Clocks::Agree);
        assert_eq!(judge(&c(&[("b", 300_000)]), lim), Clocks::Pair("b".into(), 300_000));
        // We are 5 minutes ahead: both others look 5 minutes behind.
        assert_eq!(judge(&c(&[("b", -300_000), ("c", -299_000)]), lim), Clocks::Ours(299_000));
        // b is 5 minutes ahead; we and c agree.
        assert_eq!(judge(&c(&[("b", 300_000), ("c", 1_000)]), lim), Clocks::Theirs(vec![("b".into(), 299_000)]));
        assert_eq!(judge(&c(&[("b", 1_000), ("c", -500), ("d", 300)]), lim), Clocks::Agree);
    }

    #[test]
    fn warnings_are_said_once_then_repeated_and_cleared() {
        let mut w = ClockWatch::default();
        let t = Instant::now();
        let off = c(&[("b", -300_000), ("c", -300_000)]);
        let line = w.update(&off, t).unwrap();
        assert!(line.contains("about 5 minutes ahead of"), "{line}");
        assert_eq!(w.update(&off, t + Duration::from_secs(5)), None);
        assert!(w.update(&off, t + CLOCK_REPEAT).is_some());
        // Within the limit but not within half of it: still warned, nothing new said.
        assert_eq!(w.update(&c(&[("b", -45_000), ("c", -45_000)]), t + CLOCK_REPEAT + Duration::from_secs(5)), None);
        let fixed = w.update(&c(&[("b", 100), ("c", -100)]), t + CLOCK_REPEAT + Duration::from_secs(10)).unwrap();
        assert!(fixed.contains("agree again"));
        assert_eq!(w.update(&c(&[("b", 100)]), t + CLOCK_REPEAT * 3), None);
    }
}

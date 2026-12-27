//! The hub joins the game link and the peer links.
//!
//! Reliable frames (changes) are stamped, saved to the change log, and passed along to every peer
//! except the one they came from and those linked to the home that made the change (they have it
//! from there). Live frames go to direct peers only and are never saved. Linked peers swap `Have`
//! every few seconds, so a change missed while links came and went still arrives.
//!
//! Catch-up: whoever connects (a peer, or the game server) first says what it has with `Have`.
//! Until then it is sent no changes; the answer is everything it lacks from the log, oldest
//! first, and after that it gets new changes as they come. Saving and sending happen under one
//! lock, so a change is either in the catch-up or arrives after it, never lost between.

use crate::files::Files;
use crate::frame;
use crate::hlc::{self, Hlc};
use crate::install::{self, Inst, Installer, Wanted};
use crate::hosts::{self, HostBook};
use crate::plugins::{self, Event, Kind, Registry, Status};
use crate::land::{self, Land};
use crate::store::Store;
use crate::snapshot::{self, Snapshots};
use crate::update::{self, Go, UpState};
use crate::pb::{self, change, envelope::Body, Envelope, Stamp};
use iroh::{EndpointId, PublicKey, SecretKey};
use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use tokio::sync::{broadcast, mpsc, watch};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Lane {
    /// Changes and anything that must arrive: one ordered stream per peer.
    Reliable,
    /// Poses, actions, presence: a separate stream so a large change never delays movement.
    Live,
}

#[derive(Clone)]
pub struct Outbound {
    /// The peer it came from, which does not get it back.
    pub from: Option<EndpointId>,
    /// Only for this peer: its catch-up. Everything else goes to all.
    pub to: Option<EndpointId>,
    pub lane: Lane,
    pub bytes: Arc<Vec<u8>>,
    /// The home that made the change being passed on; peers linked to it are skipped.
    pub origin: Option<Arc<str>>,
}

struct State {
    hlc: Hlc,
    next_seq: u64,
    store: Store,
    /// Online players by id: (presence frame, true if they are at this home).
    presence: HashMap<Vec<u8>, (pb::PlayerPresence, bool)>,
    game: Option<mpsc::UnboundedSender<Arc<Vec<u8>>>>,
    /// The game server has said what it has and been caught up; send it changes as they come.
    game_ready: bool,
    /// The game server said Goodbye: its link closing is a clean shutdown.
    game_clean: bool,
    registry: Registry,
    installer: Installer,
    /// Notices for the ops that wait for the game server to connect.
    notices: Vec<String>,
    /// Maintenance mode: the world is frozen until contact is back.
    paused: bool,
    /// Player homes and protected areas.
    land: Land,
    /// The areas as last sent to the game server.
    areas_sent: Vec<pb::Area>,
    /// Players who asked to move their home here, by uuid: (name, old home, when asked).
    moves: HashMap<Vec<u8>, (String, String, std::time::Instant)>,
    /// What each linked home last said it holds, and when (wall ms): what the log may trim.
    peer_have: HashMap<String, (HashMap<String, u64>, i64)>,
    /// Linked homes' names by key, for hosts listed without a name.
    peer_names: HashMap<Vec<u8>, String>,
    /// World copies: this host's, and the one this home is joining from (crate::snapshot).
    snaps: Snapshots,
    /// When this home, joining, first asked a linked host for a world copy.
    snap_asked: Option<std::time::Instant>,
    /// The game server's Minecraft version, from its ready request.
    game_version: String,
    /// The game told us its ops this run (see send_ops).
    ops_seeded: bool,
    /// The game told us its whitelist this run (see send_whitelist).
    wl_seeded: bool,
    /// The game told us its shared settings this run (see send_settings).
    set_seeded: bool,
    /// The newest signed release of Dirtblock itself (crate::update).
    release: Option<pb::Release>,
    up: UpState,
    /// Players were warned of a restart for this build, at this time.
    countdown: Option<(u64, std::time::Instant)>,
    /// The release whose program was checked, and the checked copy (None: no new program here).
    staged: Option<(u64, Option<std::path::PathBuf>)>,
    /// Since when this home waits for its turn at this build.
    ring_wait: Option<(u64, std::time::Instant)>,
    /// Handed over to the update; nothing more is started.
    going: bool,
    /// Tell the other homes what this one holds and runs at the next tick.
    report_soon: bool,
}

/// A home not heard from for this long no longer holds back trimming (the long-split limit:
/// it goes through the long-split vote when it is back anyway).
const TRIM_GONE_MS: i64 = 7 * 24 * 3600 * 1000;

/// How long after losing a home its area gets a wall (spec: 30 seconds).
const WALL_AFTER: std::time::Duration = std::time::Duration::from_secs(30);
/// How long a move request waits for this home's host.
const MOVE_ASK_FOR: std::time::Duration = std::time::Duration::from_secs(30 * 60);
const MOVE_HOPS: u32 = 3;
/// The widest area a home may claim, in blocks per side.
const MAX_AREA: i32 = 512;

#[derive(Clone)]
pub struct Hub {
    home_id: String,
    key: SecretKey,
    pub files: Arc<Files>,
    state: Arc<Mutex<State>>,
    to_peers: broadcast::Sender<Outbound>,
    /// Homes linked to us now, and the homes each of them says it is linked to.
    links: Arc<Mutex<Links>>,
    data_dir: Arc<std::path::PathBuf>,
    /// Where other homes can dial this one ("ip:port"), for invites and host lists.
    announce: Arc<Vec<String>>,
    /// The current host list, for the links.
    hosts_tx: Arc<watch::Sender<Vec<pb::Host>>>,
    /// The invite code this home is joining with, if it is joining.
    join_tx: Arc<watch::Sender<Option<String>>>,
    /// When a frame last came from another home (wall ms).
    last_heard: Arc<std::sync::atomic::AtomicI64>,
    /// Test only: links to other homes are cut (see `netcut`).
    cut: Arc<std::sync::atomic::AtomicBool>,
    /// Test only: links to these homes alone are cut (`netcut on <home>`).
    cut_keys: Arc<Mutex<std::collections::HashSet<EndpointId>>>,
    test_hooks: Arc<std::sync::atomic::AtomicBool>,
    /// The key releases must be signed with.
    release_key: Option<PublicKey>,
    /// An update to carry out once the network is shut down (main waits on it).
    go: Arc<Mutex<Option<Go>>>,
    go_note: Arc<tokio::sync::Notify>,
}

/// What this home can reach right now, for maintenance mode.
pub struct Contact {
    /// Other homes on the host list.
    pub others: usize,
    pub linked: usize,
    /// Linked homes that have sent everything they had since the link came up.
    pub caught_up: usize,
    /// Every other host that is not linked said goodbye (shut down normally).
    pub rest_off: bool,
    /// Milliseconds since anything came from another home.
    pub quiet_ms: i64,
}

/// Where a home waiting to join stands.
pub enum GuestState {
    Waiting,
    Approved,
    Refused(String),
}

#[derive(Default)]
struct Links {
    mine: std::collections::BTreeSet<String>,
    /// Linked homes whose answer to our Have has fully arrived.
    caught_up: std::collections::BTreeSet<String>,
    /// Homes that said goodbye: shut down, not cut off. Cleared when they link again.
    off: std::collections::BTreeSet<String>,
    theirs: HashMap<String, std::collections::HashSet<String>>,
    /// Each linked home's clock minus ours, in ms, from its latest Have.
    clocks: HashMap<String, i64>,
    /// Homes whose area is sealed here, and since when.
    sealed: HashMap<String, std::time::Instant>,
    /// Each linked home's Dirtblock build, newest failed release, and whether it is updating now.
    builds: HashMap<String, (u64, u64, bool)>,
}

pub fn is_live(env: &Envelope) -> bool {
    matches!(
        env.body,
        Some(Body::Pose(_)) | Some(Body::Action(_)) | Some(Body::Presence(_)) | Some(Body::Check(_)) | Some(Body::Sections(_))
            | Some(Body::Mobs(_)) | Some(Body::Hit(_)) | Some(Body::Command(_)) | Some(Body::Reply(_))
    )
}

impl Hub {
    #[allow(clippy::too_many_arguments)]
    pub fn new(home_id: String, mut store: Store, key: SecretKey, book: HostBook, files: Arc<Files>, installer: Installer, data_dir: std::path::PathBuf, announce: Vec<String>, release_key: Option<PublicKey>) -> Self {
        let (to_peers, _) = broadcast::channel(4096);
        let mut hlc = Hlc::new(home_id.clone());
        if let Some(latest) = store.latest() {
            hlc.observe(latest); // never stamp behind what is already in the log
        }
        let next_seq = store.max_seq(&home_id) + 1;
        // Proposals and votes: replayed from the log, so every home works them out the same way.
        let mut registry = Registry::new(book);
        let mut land = Land::default();
        let mut release: Option<pb::Release> = None;
        let version = registry.host_list_version();
        match store.missing(&HashMap::new(), None, None) {
            Ok(all) => {
                for c in all {
                    let Some(s) = c.stamp.clone() else { continue };
                    match c.body {
                        Some(change::Body::Proposal(p)) => drop(registry.add_proposal(&s, p)),
                        Some(change::Body::Clash(p)) => drop(registry.add_clash(&s, p)),
                        Some(change::Body::Vote(v)) => drop(registry.add_vote(&s, v)),
                        Some(change::Body::OpSeed(x)) => drop(registry.add_op_seed(&s, x)),
                        Some(change::Body::Op(p)) => drop(registry.add_op(&s, p)),
                        Some(change::Body::WlSeed(x)) => drop(registry.add_wl_seed(&s, x)),
                        Some(change::Body::Wl(c)) => drop(registry.add_wl(&s, c)),
                        Some(change::Body::SetSeed(x)) => drop(registry.add_set_seed(&s, x)),
                        Some(change::Body::Set(c)) => drop(registry.add_set(&s, c)),
                        Some(change::Body::Hosts(l)) => drop(registry.add_host_list(&s, l)),
                        Some(change::Body::Invite(i)) => drop(registry.add_invite(&s, i)),
                        Some(change::Body::Registration(r)) if land::valid_home(&r) => drop(land.add_home(&s, r)),
                        Some(change::Body::Claim(c)) if land::valid_claim(&c) => land.add_claim(&s, c),
                        Some(change::Body::Release(r)) if update::valid(&r, release_key.as_ref()) => {
                            if release.as_ref().is_none_or(|o| o.build < r.build) {
                                release = Some(r);
                            }
                        }
                        _ => {}
                    }
                }
            }
            Err(e) => tracing::error!("reading the change log for votes failed: {e:#}"),
        }
        if registry.host_list_version() != version {
            if let Err(e) = hosts::save(&data_dir, registry.book.history()) {
                tracing::error!("saving the host list failed: {e:#}");
            }
        }
        let (hosts_tx, _) = watch::channel(registry.book.current().hosts.clone());
        let join = std::fs::read_to_string(data_dir.join("join.code")).ok().map(|s| s.trim().to_string());
        let (join_tx, _) = watch::channel(join);
        Self {
            state: Arc::new(Mutex::new(State {
                hlc,
                next_seq,
                store,
                presence: HashMap::new(),
                game: None,
                game_ready: false,
                game_clean: false,
                registry,
                installer,
                notices: Vec::new(),
                paused: false,
                land,
                areas_sent: Vec::new(),
                moves: HashMap::new(),
                peer_have: HashMap::new(),
                peer_names: HashMap::new(),
                snaps: Snapshots::open(&data_dir),
                snap_asked: None,
                game_version: String::new(),
                ops_seeded: false,
                wl_seeded: false,
                set_seeded: false,
                release,
                up: UpState::load(&data_dir),
                countdown: None,
                staged: None,
                ring_wait: None,
                going: false,
                report_soon: false,
            })),
            home_id,
            key,
            files,
            to_peers,
            links: Arc::new(Mutex::new(Links::default())),
            data_dir: Arc::new(data_dir),
            announce: Arc::new(announce),
            hosts_tx: Arc::new(hosts_tx),
            join_tx: Arc::new(join_tx),
            last_heard: Arc::new(std::sync::atomic::AtomicI64::new(hlc::mono_ms())),
            cut: Arc::new(std::sync::atomic::AtomicBool::new(false)),
            cut_keys: Arc::default(),
            test_hooks: Arc::new(std::sync::atomic::AtomicBool::new(false)),
            release_key,
            go: Arc::default(),
            go_note: Arc::default(),
        }
    }

    pub fn watch_hosts(&self) -> watch::Receiver<Vec<pb::Host>> {
        self.hosts_tx.subscribe()
    }

    pub fn watch_join(&self) -> watch::Receiver<Option<String>> {
        self.join_tx.subscribe()
    }

    pub fn announce(&self) -> &[String] {
        &self.announce
    }

    /// A reliable frame for one peer only.
    pub fn send_to(&self, peer: EndpointId, env: &Envelope) {
        let _ = self.to_peers.send(Outbound { from: None, to: Some(peer), lane: Lane::Reliable, bytes: Arc::new(frame::encode(env)), origin: None });
    }

    /// A frame for one peer only, on the live lane: it does not count as the peer's catch-up, so
    /// changes keep being held back from it (a home joining from a world copy).
    fn send_live_to(&self, peer: EndpointId, env: &Envelope) {
        let _ = self.to_peers.send(Outbound { from: None, to: Some(peer), lane: Lane::Live, bytes: Arc::new(frame::encode(env)), origin: None });
    }

    pub fn home_id(&self) -> &str {
        &self.home_id
    }

    pub fn subscribe(&self) -> broadcast::Receiver<Outbound> {
        self.to_peers.subscribe()
    }

    fn send_peers(&self, from: Option<EndpointId>, lane: Lane, env: &Envelope) {
        let origin = match &env.body {
            Some(Body::Change(c)) if from.is_some() => c.stamp.as_ref().map(|s| Arc::from(s.home_id.as_str())),
            _ => None,
        };
        let _ = self.to_peers.send(Outbound { from, to: None, lane, bytes: Arc::new(frame::encode(env)), origin });
    }

    /// Send to the game server. Changes wait until it has been caught up: the log holds them.
    fn send_game(st: &mut State, env: &Envelope) {
        if matches!(env.body, Some(Body::Change(_))) && !st.game_ready {
            return;
        }
        if let Some(tx) = &st.game {
            if tx.send(Arc::new(frame::encode(env))).is_err() {
                st.game = None;
                st.game_ready = false;
            }
        }
    }

    /// Tell the game server a change of its own is saved in the log.
    fn ack(st: &mut State, s: &Stamp) {
        if let Some(tx) = &st.game {
            let env = Envelope { body: Some(Body::Ack(pb::Ack { time_ms: s.time_ms, counter: s.counter })) };
            let _ = tx.send(Arc::new(frame::encode(&env)));
        }
    }

    /// Every change the holder of `have` lacks, as one run of frames.
    fn catch_up(st: &mut State, have: &HashMap<String, u64>, skip_home: Option<&str>, own_after: Option<&Stamp>) -> (usize, Vec<u8>) {
        let changes = match st.store.missing(have, skip_home, own_after) {
            Ok(c) => c,
            Err(e) => {
                tracing::error!("reading the change log failed: {e:#}");
                return (0, Vec::new());
            }
        };
        let mut bytes = Vec::new();
        for c in &changes {
            bytes.extend(frame::encode(&Envelope { body: Some(Body::Change(c.clone())) }));
        }
        (changes.len(), bytes)
    }

    /// The game server connected: tell it who is online elsewhere. Changes follow its `Have`.
    pub fn attach_game(&self, tx: mpsc::UnboundedSender<Arc<Vec<u8>>>) {
        let mut st = self.state.lock().unwrap();
        st.game_ready = false;
        // Tells the game server which home it is, for the stamps it puts on its changes.
        let hello = pb::Hello { home_id: self.home_id.clone(), protocol: crate::peers::PROTOCOL, ..Default::default() };
        let _ = tx.send(Arc::new(frame::encode(&Envelope { body: Some(Body::Hello(hello)) })));
        // Local players reconnect on their own; drop them so a crashed server does not leave ghosts.
        st.presence.retain(|_, (_, local)| !*local);
        for (p, _) in st.presence.values() {
            let env = Envelope { body: Some(Body::Presence(p.clone())) };
            let _ = tx.send(Arc::new(frame::encode(&env)));
        }
        // Always say which: a game left frozen by an earlier run of this service unfreezes.
        let m = if st.paused {
            pb::Maintenance { on: true, reason: "no contact with other homes, and this home's internet is down".into() }
        } else {
            pb::Maintenance { on: false, reason: "in contact".into() }
        };
        let _ = tx.send(Arc::new(frame::encode(&Envelope { body: Some(Body::Maintenance(m)) })));
        st.game_clean = false;
        st.game = Some(tx);
        self.send_homes(&mut st);
        st.areas_sent.clear();
        // Clash votes passed while the game was away (or before it last stopped).
        let passed: Vec<plugins::Hash> = st.registry.clashes.iter()
            .filter(|(_, e)| matches!(e.status, Status::Approved(_))).map(|(h, _)| *h).collect();
        Self::send_restores(&mut st, &passed);
        drop(st);
        self.refresh_areas();
        let mut st = self.state.lock().unwrap();
        let waiting = std::mem::take(&mut st.notices);
        if !waiting.is_empty() {
            Self::notify(&mut st, 0, waiting);
        }
        // A world copy still waiting to be put in place (the game server stopped before it could).
        if st.snaps.install.is_some() {
            self.send_install(&mut st);
        }
    }

    pub fn detach_game(&self) {
        let gone: Vec<pb::PlayerPresence> = {
            let mut st = self.state.lock().unwrap();
            st.game = None;
            st.game_ready = false;
            let clean = st.game_clean;
            let wanted = self.wanted(&st);
            let notes = st.installer.game_stopped(clean, || wanted);
            st.notices.extend(notes);
            self.update_on_stop(&mut st, clean);
            let ids: Vec<_> = st.presence.iter().filter(|(_, (_, l))| *l).map(|(k, _)| k.clone()).collect();
            ids.into_iter().filter_map(|k| st.presence.remove(&k)).map(|(p, _)| p).collect()
        };
        for mut p in gone {
            p.online = false;
            self.send_peers(None, Lane::Live, &Envelope { body: Some(Body::Presence(p)) });
        }
        // After every list the game sent (same lane, in order): the other homes can carry on with
        // its mobs at once, without waiting in case more is on the way.
        let stopped = pb::Mobs { run_by: self.home_id.clone(), stopped: true, ..Default::default() };
        self.send_peers(None, Lane::Reliable, &Envelope { body: Some(Body::Mobs(stopped)) });
    }

    /// A frame from this home's game server.
    pub fn from_game(&self, mut env: Envelope) {
        let lane = if is_live(&env) { Lane::Live } else { Lane::Reliable };
        {
            let mut st = self.state.lock().unwrap();
            match &mut env.body {
                Some(Body::Change(c)) => {
                    // The game server stamps its own changes, since it must know a block's stamp the
                    // moment it changes. Keep that stamp; only stamp changes that come without one.
                    match &mut c.stamp {
                        Some(s) if s.time_ms > 0 => {
                            if s.home_id.is_empty() {
                                s.home_id = self.home_id.clone();
                            }
                            st.hlc.observe(s);
                        }
                        _ => c.stamp = Some(st.hlc.now()),
                    }
                    let stamp = c.stamp.clone().unwrap_or_default();
                    // The game resends what it had not heard back about when the link broke.
                    if st.store.has_stamp(&stamp) {
                        Self::ack(&mut st, &stamp);
                        return;
                    }
                    c.home_seq = st.next_seq;
                    st.next_seq += 1;
                    if let Err(e) = st.store.append(c) {
                        tracing::error!("saving a change failed: {e:#}");
                        return; // not acked: the game sends it again
                    }
                    Self::ack(&mut st, &stamp);
                    let chat = matches!(c.body, Some(change::Body::Chat(_)));
                    // Under the lock, so a peer's catch-up and this broadcast cannot cross.
                    self.send_peers(None, lane, &env);
                    // Chat also goes on the live lane, so it never waits behind a burst of block and
                    // item changes. Whichever copy arrives first is kept; the store skips the other.
                    if chat {
                        self.send_peers(None, Lane::Live, &env);
                    }
                    return;
                }
                Some(Body::Have(h)) => {
                    // The game server's own changes come from it, so it never needs them back.
                    // Its own changes too, if it crashed after sending them and before saving them.
                    let (n, bytes) = Self::catch_up(&mut st, &h.seen, Some(&self.home_id), h.own_after.as_ref());
                    tracing::info!(changes = n, own_after = h.own_after.as_ref().map(|s| s.time_ms), "catching up the game server");
                    if let Some(tx) = &st.game {
                        if !bytes.is_empty() {
                            let _ = tx.send(Arc::new(bytes));
                        }
                        st.game_ready = true;
                    }
                    return;
                }
                Some(Body::Presence(p)) => {
                    p.home_id = self.home_id.clone();
                    if p.online && p.player_id.len() == 16 && st.land.home_of(&p.player_id).is_none() {
                        self.register(&mut st, p.player_id.clone(), p.name.clone(), false);
                    }
                    if p.online {
                        st.presence.insert(p.player_id.clone(), (p.clone(), true));
                    } else {
                        st.presence.remove(&p.player_id);
                    }
                }
                Some(Body::Goodbye(_)) => {
                    st.game_clean = true;
                    return;
                }
                Some(Body::Request(r)) => {
                    let r = r.clone();
                    self.request(&mut st, r);
                    return;
                }
                Some(Body::Hello(_)) | Some(Body::Notice(_)) | None => return,
                _ => {}
            }
        }
        self.send_peers(None, lane, &env);
    }

    /// A frame from a peer.
    pub fn from_peer(&self, peer: EndpointId, peer_home: &str, env: Envelope) {
        if self.is_cut_peer(&peer) {
            return; // test: as if the frame never arrived
        }
        self.last_heard.store(hlc::mono_ms(), std::sync::atomic::Ordering::Relaxed);
        let mut st = self.state.lock().unwrap();
        match &env.body {
            Some(Body::Change(c)) => {
                let Some(stamp) = &c.stamp else { return };
                if stamp.home_id == self.home_id || st.store.has(&stamp.home_id, c.home_seq) {
                    return; // our own change coming back, or a repeat
                }
                let (mut land_changed, mut areas_changed) = (false, false);
                // Proposals and votes must carry a host's signature, or they are not kept or passed on.
                let event = match &c.body {
                    Some(change::Body::Proposal(p)) => {
                        if !st.registry.valid_proposal(p) {
                            tracing::warn!(home = %peer_home, "dropped a plugin proposal with a bad signature");
                            return;
                        }
                        st.registry.add_proposal(stamp, p.clone())
                    }
                    Some(change::Body::Clash(p)) => {
                        if !plugins::valid_clash(p) {
                            tracing::warn!(home = %peer_home, "dropped a clash proposal with a bad signature");
                            return;
                        }
                        st.registry.add_clash(stamp, p.clone())
                    }
                    Some(change::Body::Vote(v)) => {
                        if !st.registry.valid_vote(v) {
                            tracing::warn!(home = %peer_home, "dropped a vote with a bad signature");
                            return;
                        }
                        st.registry.add_vote(stamp, v.clone())
                    }
                    Some(change::Body::OpSeed(x)) => {
                        if !crate::ops::valid_seed(x) {
                            tracing::warn!(home = %peer_home, "dropped an op seed with a bad signature");
                            return;
                        }
                        st.registry.add_op_seed(stamp, x.clone())
                    }
                    Some(change::Body::Op(p)) => {
                        if !crate::ops::valid_proposal(p) {
                            tracing::warn!(home = %peer_home, "dropped an op proposal with a bad signature");
                            return;
                        }
                        st.registry.add_op(stamp, p.clone())
                    }
                    Some(change::Body::WlSeed(x)) => {
                        if !crate::ops::valid_wl_seed(x) {
                            tracing::warn!(home = %peer_home, "dropped a whitelist seed with a bad signature");
                            return;
                        }
                        st.registry.add_wl_seed(stamp, x.clone())
                    }
                    Some(change::Body::Wl(c)) => {
                        if !crate::ops::valid_wl(c) {
                            tracing::warn!(home = %peer_home, "dropped a whitelist change with a bad signature");
                            return;
                        }
                        st.registry.add_wl(stamp, c.clone())
                    }
                    Some(change::Body::SetSeed(x)) => {
                        if !crate::ops::valid_set_seed(x) {
                            tracing::warn!(home = %peer_home, "dropped a settings seed with a bad signature");
                            return;
                        }
                        st.registry.add_set_seed(stamp, x.clone())
                    }
                    Some(change::Body::Set(c)) => {
                        if !crate::ops::valid_set(c) {
                            tracing::warn!(home = %peer_home, "dropped a settings change with a bad signature");
                            return;
                        }
                        st.registry.add_set(stamp, c.clone())
                    }
                    Some(change::Body::Hosts(l)) => {
                        if !hosts::valid_list(l) {
                            tracing::warn!(home = %peer_home, "dropped a host list with a bad signature");
                            return;
                        }
                        st.registry.add_host_list(stamp, l.clone())
                    }
                    Some(change::Body::Invite(i)) => {
                        if !hosts::valid_invite(i) {
                            tracing::warn!(home = %peer_home, "dropped an invite with a bad signature");
                            return;
                        }
                        st.registry.add_invite(stamp, i.clone())
                    }
                    Some(change::Body::Registration(r)) => {
                        if !land::valid_home(r) {
                            tracing::warn!(home = %peer_home, "dropped a player home with a bad signature");
                            return;
                        }
                        land_changed |= st.land.add_home(stamp, r.clone());
                        vec![]
                    }
                    Some(change::Body::Claim(cl)) => {
                        if !land::valid_claim(cl) {
                            tracing::warn!(home = %peer_home, "dropped a claim with a bad signature");
                            return;
                        }
                        st.land.add_claim(stamp, cl.clone());
                        areas_changed = true;
                        vec![]
                    }
                    Some(change::Body::Release(r)) => {
                        if !update::valid(r, self.release_key.as_ref()) {
                            tracing::warn!(home = %peer_home, "dropped a release that is not signed with the release key");
                            return;
                        }
                        if st.release.as_ref().is_none_or(|o| o.build < r.build) {
                            tracing::info!(build = r.build, "a new Dirtblock release");
                            st.release = Some(r.clone());
                        }
                        vec![]
                    }
                    _ => vec![],
                };
                let skew = st.hlc.observe(stamp);
                if skew > hlc::SKEW_WARN_MS {
                    tracing::warn!(home = %stamp.home_id, skew_ms = skew, "a home's clock is ahead of ours");
                }
                if let Err(e) = st.store.append(c) {
                    tracing::error!("saving a change failed: {e:#}");
                }
                Self::send_game(&mut st, &env);
                self.send_peers(Some(peer), Lane::Reliable, &env);
                // After the change is saved and passed on, so votes this causes come after it.
                self.on_events(&mut st, event);
                if land_changed {
                    self.send_homes(&mut st);
                }
                if areas_changed {
                    drop(st);
                    self.refresh_areas();
                }
            }
            Some(Body::Have(h)) => {
                if h.wall_ms != 0 {
                    self.links.lock().unwrap().clocks.insert(peer_home.to_string(), h.wall_ms - hlc::wall_ms());
                }
                st.peer_have.insert(peer_home.to_string(), (h.seen.clone(), hlc::wall_ms()));
                self.links.lock().unwrap().builds.insert(peer_home.to_string(), (h.build, h.failed_build, h.updating));
                st.peer_names.insert(peer.as_bytes().to_vec(), peer_home.to_string());
                if h.report {
                    return; // only what it holds, for trimming
                }
                let (n, changes) = Self::catch_up(&mut st, &h.seen, None, None);
                tracing::info!(home = %peer_home, changes = n, "catching up a home");
                // Who plays here goes first, on the same lane: changes made during a split are
                // settled there knowing which of their takers are playing here.
                let mut bytes = Vec::new();
                for (p, _) in st.presence.values().filter(|(_, local)| *local) {
                    bytes.extend(frame::encode(&Envelope { body: Some(Body::Presence(p.clone())) }));
                }
                bytes.extend(changes);
                bytes.extend(frame::encode(&Envelope { body: Some(Body::CaughtUp(pb::CaughtUp {})) }));
                // Sent even when empty: it tells the link the peer is caught up.
                let _ = self.to_peers.send(Outbound { from: None, to: Some(peer), lane: Lane::Reliable, bytes: Arc::new(bytes), origin: None });
            }
            Some(Body::Presence(p)) => {
                if p.online {
                    st.presence.insert(p.player_id.clone(), (p.clone(), false));
                } else {
                    st.presence.remove(&p.player_id);
                }
                Self::send_game(&mut st, &env);
            }
            Some(Body::Pose(_)) | Some(Body::Action(_)) | Some(Body::Check(_)) | Some(Body::Sections(_))
            | Some(Body::Mobs(_)) | Some(Body::Hit(_)) | Some(Body::Command(_)) | Some(Body::Reply(_)) => {
                Self::send_game(&mut st, &env)
            }
            Some(Body::Goodbye(_)) => {
                drop(st);
                self.links.lock().unwrap().off.insert(peer_home.to_string());
                tracing::info!(home = %peer_home, "home shut down");
                self.peer_gone(peer_home);
            }
            Some(Body::CaughtUp(_)) => {
                drop(st);
                if self.links.lock().unwrap().caught_up.insert(peer_home.to_string()) {
                    tracing::info!(home = %peer_home, "caught up from home");
                }
            }
            Some(Body::MoveAsk(m)) => {
                if m.to_home == self.home_id {
                    let lines = self.move_asked(&mut st, m.clone());
                    Self::notify(&mut st, 0, lines);
                } else if m.hops < MOVE_HOPS {
                    // Not for us: pass it on, so a home not linked to the player's server still hears.
                    drop(st);
                    let mut m = m.clone();
                    m.hops += 1;
                    self.send_peers(Some(peer), Lane::Reliable, &Envelope { body: Some(Body::MoveAsk(m)) });
                }
            }
            Some(Body::Links(l)) => {
                drop(st);
                self.links.lock().unwrap().theirs.insert(peer_home.to_string(), l.homes.iter().cloned().collect());
            }
            Some(Body::SnapshotAsk(_)) => {
                // Our newest copy whose files are all here, or none.
                let info = st.snaps.list.iter().rev().find(|i| {
                    [&i.zip_sha256, &i.kept_sha256].iter().all(|h| snapshot::hash_of(h).is_some_and(|h| self.files.has(&h)))
                }).cloned();
                tracing::info!(home = %peer_home, has = info.is_some(), "a joining home asked for a world copy");
                drop(st);
                self.send_live_to(peer, &Envelope { body: Some(Body::SnapshotOffer(pb::SnapshotOffer { info })) });
            }
            Some(Body::SnapshotOffer(o)) => {
                if !matches!(st.snaps.joining, Some(None)) {
                    return; // chosen already, or not joining
                }
                match o.info.clone().filter(|i| i.zip_sha256.len() == 32 && i.kept_sha256.len() == 32) {
                    Some(info) => {
                        let mb = (info.zip_size + info.kept_size).div_ceil(1024 * 1024);
                        let mut lines = vec![format!("Downloading a copy of the world from {peer_home} ({mb} MB, made by {}).", info.made_by)];
                        if !info.game_version.is_empty() && !st.game_version.is_empty() && info.game_version != st.game_version {
                            lines.push(format!("Note: that copy was made on Minecraft {}, and this server runs {}.", info.game_version, st.game_version));
                        }
                        st.snaps.set_joining(Some(Some(info)));
                        Self::notify(&mut st, 0, lines);
                    }
                    None => {
                        st.snaps.nones.insert(peer_home.to_string());
                        // Every other host said no (a host that never answers: SNAP_ASK_FOR).
                        let me = self.key.public();
                        let others = st.registry.book.current().hosts.iter().filter(|h| h.public_key != me.as_bytes()).count();
                        if st.snaps.nones.len() >= others {
                            self.snap_fallback(&mut st, "No linked home has a world copy yet");
                        }
                    }
                }
            }
            _ => {}
        }
    }

    /// What this home holds, to send a peer right after Hello.
    pub fn have(&self) -> pb::Have {
        let st = self.state.lock().unwrap();
        // Joining from a world copy: no catch-up until the copy is in the log's place.
        pb::Have {
            seen: st.store.have(),
            own_after: None,
            wall_ms: hlc::wall_ms(),
            report: st.snaps.joining.is_some(),
            build: st.up.running(),
            failed_build: st.up.failed,
            updating: Self::updating(&st),
        }
    }

    /// Frames to send a peer right after it connects: who is playing here now.
    pub fn greeting(&self) -> Vec<Arc<Vec<u8>>> {
        let st = self.state.lock().unwrap();
        st.presence
            .values()
            .filter(|(_, local)| *local)
            .map(|(p, _)| Arc::new(frame::encode(&Envelope { body: Some(Body::Presence(p.clone())) })))
            .collect()
    }

    /// A peer said Hello: tell the others we are linked to it now.
    pub fn linked(&self, peer: EndpointId, hello: &pb::Hello) {
        let peer_home = hello.home_id.as_str();
        {
            let mut st = self.state.lock().unwrap();
            if st.registry.book.learn(peer.as_bytes(), peer_home, &hello.addrs) {
                Self::save_hosts(&st, &self.data_dir);
            }
            if matches!(st.snaps.joining, Some(None)) {
                st.snap_asked.get_or_insert_with(std::time::Instant::now);
                self.send_live_to(peer, &Envelope { body: Some(Body::SnapshotAsk(pb::SnapshotAsk {})) });
            }
        }
        let new = {
            let mut l = self.links.lock().unwrap();
            l.off.remove(peer_home);
            l.mine.insert(peer_home.to_string())
        };
        if new {
            self.send_links();
        }
    }

    /// Tell every peer which homes we are linked to.
    pub fn send_links(&self) {
        let homes = self.links.lock().unwrap().mine.iter().cloned().collect();
        self.send_peers(None, Lane::Live, &Envelope { body: Some(Body::Links(pb::Links { homes })) });
    }

    /// Whether this peer says it is linked to the home that made a change: then it has it.
    pub fn has_from_source(&self, peer_home: &str, origin: &str) -> bool {
        self.links.lock().unwrap().theirs.get(peer_home).is_some_and(|h| h.contains(origin))
    }

    /// A peer left or dropped: its players disappear here.
    /// Tell the linked homes what this one holds, so each knows what it may trim.
    pub fn report_have(&self) {
        let mut have = self.have();
        have.report = true;
        self.send_peers(None, Lane::Reliable, &Envelope { body: Some(Body::Have(have)) });
    }

    /// Trim the change log of changes later ones replaced, where every home holds both
    /// (crate::compact). Returns what happened, for the log or the op who asked.
    pub fn compact(&self) -> Vec<String> {
        let mut st = self.state.lock().unwrap();
        self.compact_locked(&mut st)
    }

    fn compact_locked(&self, st: &mut State) -> Vec<String> {
        let now = hlc::wall_ms();
        let me = self.key.public();
        let others: Vec<String> = st.registry.book.current().hosts.iter()
            .filter(|h| h.public_key != me.as_bytes())
            .map(|h| if h.home_id.is_empty() { st.peer_names.get(&h.public_key).cloned().unwrap_or_default() } else { h.home_id.clone() })
            .collect();
        let mut haves = Vec::new();
        let mut waiting = Vec::new();
        for home in &others {
            let heard = st.peer_have.get(home).map(|(_, t)| *t).unwrap_or(0).max(st.store.newest_from(home));
            match st.peer_have.get(home) {
                _ if !home.is_empty() && now - heard > TRIM_GONE_MS => {} // gone over a week
                Some((seen, _)) => haves.push(seen.clone()),
                None => waiting.push(if home.is_empty() { "a host not linked yet".into() } else { home.clone() }),
            }
        }
        if !waiting.is_empty() {
            return vec![format!("Change log not trimmed: no word yet from {} about what it holds.", waiting.join(", "))];
        }
        let all = match st.store.missing(&HashMap::new(), None, None) {
            Ok(a) => a,
            Err(e) => return vec![format!("Change log not trimmed: reading it failed: {e:#}")],
        };
        let held = |home: &str, seq: u64| haves.iter().all(|h| h.get(home).is_some_and(|&n| n >= seq));
        let trim = crate::compact::plan(&all, held);
        let before = st.store.size();
        if trim.is_empty() {
            return vec![format!("Change log: nothing to trim ({} changes, {} KB).", all.len(), before / 1024)];
        }
        let started = std::time::Instant::now();
        if let Err(e) = st.store.compact(&trim) {
            tracing::error!("trimming the change log failed: {e:#}");
            return vec![format!("Change log not trimmed: {e:#}")];
        }
        let after = st.store.size();
        tracing::info!(trimmed = trim.len(), changes = all.len(), before, after, ms = started.elapsed().as_millis() as u64, "change log trimmed");
        vec![format!("Change log trimmed: {} of {} changes replaced by later ones, {} KB -> {} KB.",
            trim.len(), all.len(), before / 1024, after / 1024)]
    }

    pub fn peer_gone(&self, peer_home: &str) {
        let changed = {
            let mut l = self.links.lock().unwrap();
            l.theirs.remove(peer_home);
            l.caught_up.remove(peer_home);
            l.clocks.remove(peer_home);
            l.builds.remove(peer_home);
            l.mine.remove(peer_home)
        };
        if changed {
            self.send_links();
        }
        let mut st = self.state.lock().unwrap();
        st.presence.retain(|_, (p, local)| *local || p.home_id != peer_home);
        let env = Envelope { body: Some(Body::Goodbye(pb::Goodbye { home_id: peer_home.to_string() })) };
        Self::send_game(&mut st, &env);
    }

    pub fn say_goodbye(&self) {
        let env = Envelope { body: Some(Body::Goodbye(pb::Goodbye { home_id: self.home_id.clone() })) };
        self.send_peers(None, Lane::Reliable, &env);
    }

    // ---- Maintenance mode ----

    pub fn contact(&self) -> Contact {
        let hosts: Vec<String> = {
            let st = self.state.lock().unwrap();
            st.registry.book.current().hosts.iter().filter(|h| h.public_key != self.key.public().as_bytes()).map(|h| h.home_id.clone()).collect()
        };
        let l = self.links.lock().unwrap();
        Contact {
            others: hosts.len(),
            linked: l.mine.len(),
            caught_up: l.caught_up.len(),
            rest_off: hosts.iter().all(|h| l.mine.contains(h) || l.off.contains(h)),
            quiet_ms: hlc::mono_ms() - self.last_heard.load(std::sync::atomic::Ordering::Relaxed),
        }
    }

    /// Each linked home's clock minus ours (ms).
    pub fn clocks(&self) -> Vec<(String, i64)> {
        self.links.lock().unwrap().clocks.iter().map(|(h, d)| (h.clone(), *d)).collect()
    }

    pub fn paused(&self) -> bool {
        self.state.lock().unwrap().paused
    }

    /// Freeze or unfreeze the game server's world, and tell the ops why.
    pub fn set_paused(&self, on: bool, reason: &str, lines: Vec<String>) {
        let mut st = self.state.lock().unwrap();
        if st.paused == on {
            return;
        }
        st.paused = on;
        tracing::warn!(on, reason, "maintenance mode");
        let env = Envelope { body: Some(Body::Maintenance(pb::Maintenance { on, reason: reason.into() })) };
        if let Some(tx) = &st.game {
            let _ = tx.send(Arc::new(frame::encode(&env)));
        }
        Self::notify(&mut st, 0, lines);
    }

    /// Tell the ops something (from outside a request).
    pub fn note(&self, lines: Vec<String>) {
        let mut st = self.state.lock().unwrap();
        Self::notify(&mut st, 0, lines);
    }

    pub fn enable_test_hooks(&self) {
        self.test_hooks.store(true, std::sync::atomic::Ordering::Relaxed);
    }

    /// Test only: links to other homes are cut.
    pub fn is_cut(&self) -> bool {
        self.cut.load(std::sync::atomic::Ordering::Relaxed)
    }

    /// Test only: the link to this peer is cut, by `netcut on` or `netcut on <its home>`.
    pub fn is_cut_peer(&self, peer: &EndpointId) -> bool {
        self.is_cut() || self.cut_keys.lock().unwrap().contains(peer)
    }

    // ---- Plugins ----

    /// Show lines to the player who asked (request_id), or to every op (0). Ops' notices wait for
    /// the game server if it is not connected.
    fn notify(st: &mut State, request_id: u32, lines: Vec<String>) {
        if lines.is_empty() {
            return;
        }
        for l in &lines {
            tracing::info!("plugins: {l}");
        }
        if st.game.is_none() {
            if request_id == 0 {
                st.notices.extend(lines);
            }
            return;
        }
        let env = Envelope { body: Some(Body::Notice(pb::PluginNotice { request_id, lines, ..Default::default() })) };
        Self::send_game(st, &env);
    }

    /// Hand the game the blocks the hosts voted to put back. The game puts each back only if the
    /// change it answers still stands there, so sending one again is harmless.
    fn send_restores(st: &mut State, ids: &[plugins::Hash]) {
        let restore: Vec<pb::ClashProposal> = ids.iter().filter_map(|id| st.registry.clashes.get(id)).map(|e| e.proposal.clone()).collect();
        if restore.is_empty() || st.game.is_none() {
            return;
        }
        let env = Envelope { body: Some(Body::Notice(pb::PluginNotice { restore, ..Default::default() })) };
        Self::send_game(st, &env);
    }

    /// Hand the game the shared op list. Sent only once this home has seeded its own ops, so a
    /// home that is starting up never deops its ops before they are on the list.
    fn send_ops(st: &mut State) {
        if st.game.is_none() || !st.ops_seeded {
            return;
        }
        let ops = st.registry.ops.list.values().cloned().collect();
        let env = Envelope { body: Some(Body::Notice(pb::PluginNotice { ops, ops_answer: true, ..Default::default() })) };
        Self::send_game(st, &env);
    }

    /// Hand the game the shared whitelist, once this home has seeded its own.
    fn send_whitelist(st: &mut State) {
        if st.game.is_none() || !st.wl_seeded {
            return;
        }
        let whitelist = st.registry.ops.whitelist.values().cloned().collect();
        let env = Envelope { body: Some(Body::Notice(pb::PluginNotice { whitelist, whitelist_answer: true, ..Default::default() })) };
        Self::send_game(st, &env);
    }

    /// Hand the game the shared settings (bans, game rules, ...), once this home has seeded its own.
    fn send_settings(st: &mut State) {
        if st.game.is_none() || !st.set_seeded {
            return;
        }
        let settings = st.registry.ops.settings.iter().map(|(k, v)| pb::Setting { key: k.clone(), value: v.clone() }).collect();
        let env = Envelope { body: Some(Body::Notice(pb::PluginNotice { settings, settings_answer: true, ..Default::default() })) };
        Self::send_game(st, &env);
    }

    /// Save, stamp and pass along a change made by this sync service itself.
    fn local_change(&self, st: &mut State, body: change::Body, player: Vec<u8>) -> pb::Stamp {
        let stamp = st.hlc.now();
        let c = pb::Change { stamp: Some(stamp.clone()), home_seq: st.next_seq, player_id: player, body: Some(body) };
        st.next_seq += 1;
        if let Err(e) = st.store.append(&c) {
            tracing::error!("saving a change failed: {e:#}");
        }
        self.send_peers(None, Lane::Reliable, &Envelope { body: Some(Body::Change(c)) });
        stamp
    }

    fn save_hosts(st: &State, dir: &std::path::Path) {
        if let Err(e) = hosts::save(dir, st.registry.book.history()) {
            tracing::error!("saving the host list failed: {e:#}");
        }
    }

    /// Tell the ops what happened, and act on it: save a new host list and hand it to the links,
    /// and vote yes on a join that answers one of this home's invites.
    fn on_events(&self, st: &mut State, events: Vec<Event>) {
        let mut queue: std::collections::VecDeque<Event> = events.into();
        while let Some(e) = queue.pop_front() {
            let lines = Self::describe(st, &e);
            Self::notify(st, 0, lines);
            match e {
                Event::HostsChanged(_) => {
                    Self::save_hosts(st, &self.data_dir);
                    let cur = st.registry.book.current().hosts.clone();
                    if !cur.iter().any(|h| h.public_key == self.key.public().as_bytes()) {
                        Self::notify(st, 0, vec!["This home is no longer on the host list: other homes will not link to it.".into()]);
                    }
                    self.hosts_tx.send_replace(cur);
                }
                Event::ClashApproved(id) => Self::send_restores(st, &[id]),
                Event::Op(crate::ops::Event::Changed) => Self::send_ops(st),
                Event::Op(crate::ops::Event::WhitelistChanged) => Self::send_whitelist(st),
                Event::Op(crate::ops::Event::SettingsChanged) => Self::send_settings(st),
                Event::HostProposed(id) => {
                    let e = &st.registry.book.proposals[&id];
                    let Ok(ih) = <hosts::Hash>::try_from(e.list.invite_sha256.as_slice()) else { continue };
                    let Some((_, inv)) = st.registry.book.invites.get(&ih) else { continue };
                    let mine = inv.by_key == self.key.public().as_bytes();
                    let voted = e.votes.iter().any(|(_, v)| v.host_key == self.key.public().as_bytes());
                    if mine && !voted && st.registry.book.status(&id) == hosts::Status::Pending {
                        let (uuid, name) = (inv.player_uuid.clone(), inv.player_name.clone());
                        let more = self.cast_vote(st, &id, true, uuid, name);
                        queue.extend(more);
                    }
                }
                _ => {}
            }
        }
    }

    /// Sign, save and count this home's vote.
    fn cast_vote(&self, st: &mut State, id: &plugins::Hash, approve: bool, player_uuid: Vec<u8>, player_name: String) -> Vec<Event> {
        let mut v = pb::Vote {
            subject_sha256: id.to_vec(),
            host_list_version: st.registry.host_list_version(),
            home_id: self.home_id.clone(),
            approve,
            player_uuid: player_uuid.clone(),
            player_name,
            ..Default::default()
        };
        plugins::sign_vote(&self.key, &mut v);
        let stamp = self.local_change(st, change::Body::Vote(v.clone()), player_uuid);
        st.registry.add_vote(&stamp, v)
    }

    fn host_names(list: &pb::HostList) -> String {
        list.hosts.iter().map(hosts::name).collect::<Vec<_>>().join(", ")
    }

    fn host_tally(st: &State, id: &plugins::Hash) -> String {
        let (yes, no) = st.registry.book.tally(id);
        format!("{yes}/{} hosts yes ({} needed), {no} no", st.registry.host_count(), st.registry.majority())
    }

    fn tally(st: &State, id: &plugins::Hash) -> String {
        let e = &st.registry.entries[id];
        let votes = e.current_votes();
        let yes: Vec<_> = votes.values().filter(|v| v.approve).collect();
        let players: std::collections::HashSet<&[u8]> = yes.iter().map(|v| v.player_uuid.as_slice()).collect();
        let no = votes.len() - yes.len();
        format!(
            "{}/{} homes yes ({} needed), {} no; {}/{} opped players",
            yes.len(), st.registry.host_count(), st.registry.majority(), no, players.len().min(plugins::MIN_PLAYERS), plugins::MIN_PLAYERS
        )
    }

    fn title(p: &pb::PluginProposal) -> String {
        if p.remove { format!("remove {}", p.name) } else { format!("{} {}", p.name, p.version) }
    }

    fn describe(st: &State, e: &Event) -> Vec<String> {
        match e {
            Event::Proposed(id) => {
                let p = &st.registry.entries[id].proposal;
                vec![format!(
                    "New plugin proposal {}: {} from {} at {}{}. Vote: /dirtblock vote {} yes|no",
                    plugins::short(id), Self::title(p), p.player_name, p.proposed_by,
                    if p.no_share { " (no-share: each host supplies the jar)" } else { "" },
                    plugins::short(id)
                )]
            }
            Event::Voted(id) => {
                let p = &st.registry.entries[id].proposal;
                vec![format!("Vote on {} ({}): {}", plugins::short(id), Self::title(p), Self::tally(st, id))]
            }
            Event::Approved(id) => {
                let p = &st.registry.entries[id].proposal;
                vec![format!("Approved {} ({}): it takes effect at each home's next restart.", plugins::short(id), Self::title(p))]
            }
            Event::Withdrawn(id) => {
                let p = &st.registry.entries[id].proposal;
                vec![format!(
                    "Approval of {} ({}) withdrawn: a host list change arrived late, and counted with it the votes are not enough. {}",
                    plugins::short(id), Self::title(p), Self::tally(st, id)
                )]
            }
            Event::HostProposed(id) => {
                let l = &st.registry.book.proposals[id].list;
                if st.registry.book.status(id) != hosts::Status::Pending {
                    return vec![];
                }
                vec![format!(
                    "Host list proposal {}: {} (proposed at {}). Hosts vote: /dirtblock vote {} yes|no",
                    plugins::short(id), l.reason, l.proposed_by, plugins::short(id)
                )]
            }
            Event::HostVoted(id) => {
                let l = &st.registry.book.proposals[id].list;
                if st.registry.book.status(id) == hosts::Status::Approved {
                    return vec![];
                }
                vec![format!("Vote on host list {} ({}): {}", plugins::short(id), l.reason, Self::host_tally(st, id))]
            }
            Event::ClashProposed(id) => {
                let p = &st.registry.clashes[id].proposal;
                if !matches!(st.registry.clashes[id].status, Status::Pending) {
                    return vec![];
                }
                vec![format!(
                    "Clash proposal {}: {} at {} asks to put back {} where {} stands now ({} after a long split). Hosts vote: /dirtblock vote {} yes|no",
                    plugins::short(id), p.player_name, p.proposed_by, p.restore_state, p.standing_state, Self::clash_where(p),
                    plugins::short(id)
                )]
            }
            Event::ClashVoted(id) => {
                let p = &st.registry.clashes[id].proposal;
                vec![format!("Vote on clash {} ({}): {}", plugins::short(id), Self::clash_where(p), Self::clash_tally(st, id))]
            }
            Event::ClashApproved(id) => {
                let p = &st.registry.clashes[id].proposal;
                vec![format!("Clash {} approved: {} goes back to {}.", plugins::short(id), Self::clash_where(p), p.restore_state)]
            }
            Event::Op(crate::ops::Event::Proposed(id)) => {
                let p = &st.registry.ops.props[id];
                if p.status != crate::ops::Status::Pending {
                    return vec![];
                }
                let by = if p.proposal.by_name.is_empty() { "the console".to_string() } else { p.proposal.by_name.clone() };
                vec![format!(
                    "Op vote {}: {by} at {} asks to {} at every home ({}). Ops vote: /dirtblock vote {} yes|no",
                    plugins::short(id), p.proposal.proposed_by, p.what(), p.tally(), plugins::short(id)
                )]
            }
            Event::Op(crate::ops::Event::Voted(id)) => {
                let p = &st.registry.ops.props[id];
                if p.status != crate::ops::Status::Pending {
                    return vec![];
                }
                vec![format!("Vote on {} ({}): {}", plugins::short(id), p.what(), p.tally())]
            }
            Event::Op(crate::ops::Event::Approved(id)) => {
                let p = &st.registry.ops.props[id];
                vec![if p.proposal.op {
                    format!("Approved {}: {} is an op at every home now.", plugins::short(id), p.name())
                } else {
                    format!("Approved {}: {} is no longer an op at any home.", plugins::short(id), p.name())
                }]
            }
            Event::Op(crate::ops::Event::Changed)
            | Event::Op(crate::ops::Event::WhitelistChanged)
            | Event::Op(crate::ops::Event::SettingsChanged) => vec![],
            Event::HostsChanged(_) => {
                let cur = st.registry.book.current();
                vec![format!("Host list version {} approved ({}). Hosts: {}.", cur.version, cur.reason, Self::host_names(cur))]
            }
        }
    }

    /// The approved plugins and where their files are, for the installer.
    fn wanted(&self, st: &State) -> Vec<Wanted> {
        let propose_dir = st.installer.propose_dir();
        let mut out = Vec::new();
        for (_, p) in st.registry.active() {
            let Ok(h) = <plugins::Hash>::try_from(p.jar_sha256.as_slice()) else { continue };
            let jar = if p.no_share {
                install::find_by_hash(&self.files, propose_dir.as_deref(), &h)
            } else if self.files.has(&h) {
                Some(self.files.path(&h))
            } else {
                None
            };
            let Some(jar) = jar else {
                tracing::warn!(plugin = %p.name, "approved, but its file is not here yet");
                continue;
            };
            let config = <plugins::Hash>::try_from(p.config_sha256.as_slice()).ok().map(|c| self.files.path(&c));
            if config.as_ref().is_some_and(|c| !c.is_file()) {
                tracing::warn!(plugin = %p.name, "approved, but its config is not here yet");
                continue;
            }
            out.push(Wanted {
                inst: Inst { name: p.name.clone(), sha: plugins::hex(&h), config_sha: plugins::hex(&p.config_sha256) },
                jar,
                config,
            });
        }
        out
    }

    /// Shared files this home should hold but does not: (hash, largest allowed size).
    pub fn missing_files(&self) -> Vec<(plugins::Hash, u64)> {
        let st = self.state.lock().unwrap();
        let mut want = st.registry.wanted_files();
        if let Some(Some(i)) = &st.snaps.joining {
            for (h, n) in [(&i.zip_sha256, i.zip_size), (&i.kept_sha256, i.kept_size)] {
                if let Some(h) = snapshot::hash_of(h) {
                    want.push((h, n));
                }
            }
        }
        if let Some(r) = &st.release {
            want.extend(update::release_files(r));
        }
        want.into_iter().filter(|(h, _)| !self.files.has(h)).collect()
    }

    pub fn shareable(&self, h: &plugins::Hash) -> bool {
        let st = self.state.lock().unwrap();
        st.registry.shareable(h) || st.snaps.holds(h) || st.release.as_ref().is_some_and(|r| update::release_files(r).iter().any(|(f, _)| f == h))
    }

    pub fn file_note(&self, line: String) {
        let mut st = self.state.lock().unwrap();
        Self::notify(&mut st, 0, vec![line]);
    }

    /// Every few seconds: catch a start that failed before the game server could connect.
    pub fn watch_plugins(&self) {
        let mut st = self.state.lock().unwrap();
        let linked = st.game.is_some();
        let notes = st.installer.watch(linked);
        if !notes.is_empty() {
            st.notices.extend(notes);
        }
        self.watch_snapshot(&mut st);
        drop(st);
        self.watch_update();
    }

    fn request(&self, st: &mut State, r: pb::PluginRequest) {
        let id = r.request_id;
        let lines = match r.kind.as_str() {
            "open" => {
                // The votes still open, for the game's tab completion. Asked every few seconds.
                let now = hlc::wall_ms();
                let mut open: Vec<String> = Vec::new();
                for (h, e) in &st.registry.entries {
                    if e.status == Status::Pending && now <= e.proposal.expires_at {
                        open.push(format!("{} plugin: {}", plugins::short(h), Self::title(&e.proposal)));
                    }
                }
                for (h, e) in &st.registry.book.proposals {
                    if st.registry.book.status(h) == hosts::Status::Pending {
                        open.push(format!("{} host list: {}", plugins::short(h), e.list.reason));
                    }
                }
                for (h, e) in &st.registry.clashes {
                    if matches!(e.status, Status::Pending) && now <= e.proposal.expires_at {
                        open.push(format!("{} clash", plugins::short(h)));
                    }
                }
                for (h, p) in &st.registry.ops.props {
                    if p.status == crate::ops::Status::Pending && now <= p.proposal.expires_at {
                        open.push(format!("{} op: {}", plugins::short(h), p.what()));
                    }
                }
                open.sort();
                if st.game.is_some() {
                    let n = pb::PluginNotice { request_id: id, open_votes: open, open_answer: true, ..Default::default() };
                    Self::send_game(st, &Envelope { body: Some(Body::Notice(n)) });
                }
                return;
            }
            "ready" => {
                st.installer.ready();
                self.update_ready(st, &r.path);
                if !r.version.is_empty() {
                    st.game_version = r.version.clone();
                }
                // Remind the ops of proposals this home has not voted on.
                let me = self.key.public().as_bytes().to_vec();
                let open: Vec<String> = st
                    .registry
                    .entries
                    .iter()
                    .filter(|(_, e)| e.status == Status::Pending && !e.current_votes().contains_key(&me))
                    .map(|(h, e)| format!("Plugin proposal {} ({}) waits for this home's vote: /dirtblock vote {} yes|no", plugins::short(h), Self::title(&e.proposal), plugins::short(h)))
                    .collect();
                let mut open = open;
                for (h, e) in &st.registry.book.proposals {
                    let voted = e.votes.iter().any(|(_, v)| v.host_key == me);
                    if !voted && st.registry.book.status(h) == hosts::Status::Pending {
                        open.push(format!("Host list proposal {} ({}) waits for this home's vote: /dirtblock vote {} yes|no", plugins::short(h), e.list.reason, plugins::short(h)));
                    }
                }
                Self::notify(st, 0, open);
                return;
            }
            "opseed" => {
                // The game's ops, sent at each start. Only the first one counts; it starts this
                // home's part of the shared list.
                if !st.registry.ops.seeded.contains(&self.home_id) {
                    let mut seed = pb::OpSeed { home_id: self.home_id.clone(), ops: r.ops.clone(), ..Default::default() };
                    crate::ops::sign_seed(&self.key, &mut seed);
                    let stamp = self.local_change(st, change::Body::OpSeed(seed.clone()), vec![]);
                    let ev = st.registry.add_op_seed(&stamp, seed);
                    tracing::info!(ops = r.ops.len(), "this home's ops start the shared op list");
                    drop(ev);
                }
                st.ops_seeded = true;
                Self::send_ops(st);
                return;
            }
            "wlseed" => {
                if !st.registry.ops.wl_seeded.contains(&self.home_id) {
                    let mut seed = pb::WhitelistSeed { home_id: self.home_id.clone(), players: r.ops.clone(), ..Default::default() };
                    crate::ops::sign_wl_seed(&self.key, &mut seed);
                    let stamp = self.local_change(st, change::Body::WlSeed(seed.clone()), vec![]);
                    drop(st.registry.add_wl_seed(&stamp, seed));
                    tracing::info!(players = r.ops.len(), "this home's whitelist joins the shared whitelist");
                }
                st.wl_seeded = true;
                Self::send_whitelist(st);
                return;
            }
            "whitelist" => self.change_whitelist(st, &r),
            "setseed" => {
                if !st.registry.ops.set_seeded.contains(&self.home_id) {
                    let mut seed = pb::SettingSeed { home_id: self.home_id.clone(), settings: r.settings.clone(), ..Default::default() };
                    crate::ops::sign_set_seed(&self.key, &mut seed);
                    let stamp = self.local_change(st, change::Body::SetSeed(seed.clone()), vec![]);
                    drop(st.registry.add_set_seed(&stamp, seed));
                    tracing::info!(settings = r.settings.len(), "this home's settings join the shared settings");
                }
                st.set_seeded = true;
                Self::send_settings(st);
                return;
            }
            "set" => self.change_settings(st, &r),
            "op" => self.propose_op(st, &r),
            "propose" => self.propose(st, &r),
            "vote" => self.vote(st, &r),
            "invite" => self.invite(st, &r),
            "join" => self.join(st, &r),
            "unhost" => self.unhost(st, &r),
            "hosts" => self.hosts_list(st),
            "netcut" if self.test_hooks.load(std::sync::atomic::Ordering::Relaxed) && !r.arg.is_empty() => {
                let key = st.registry.book.current().hosts.iter().find(|h| h.home_id == r.arg)
                    .and_then(|h| <[u8; 32]>::try_from(h.public_key.as_slice()).ok())
                    .and_then(|b| EndpointId::from_bytes(&b).ok());
                match key {
                    None => vec![format!("No home is called {}.", r.arg)],
                    Some(key) => {
                        let mut k = self.cut_keys.lock().unwrap();
                        if r.flag { k.insert(key); } else { k.remove(&key); }
                        tracing::warn!(cut = r.flag, home = %r.arg, "test: link to one home {}", if r.flag { "cut" } else { "restored" });
                        vec![format!("Test: link to {} {}.", r.arg, if r.flag { "cut" } else { "restored" })]
                    }
                }
            }
            "netcut" if self.test_hooks.load(std::sync::atomic::Ordering::Relaxed) => {
                self.cut.store(r.flag, std::sync::atomic::Ordering::Relaxed);
                tracing::warn!(cut = r.flag, "test: links to other homes {}", if r.flag { "cut" } else { "restored" });
                vec![format!("Test: links to other homes {}.", if r.flag { "cut" } else { "restored" })]
            }
            "claim" => self.claim(st, &r),
            "clash" => self.propose_clash(st, &r),
            "unclaim" => self.unclaim(st, &r),
            "areas" => self.areas_list(st),
            "homeof" => self.home_line(st, &r),
            "reregister" => self.reregister(st, &r),
            "accept" => self.accept_move(st, &r),
            "decline" => self.decline_move(st, &r),
            "testjoin" if self.test_hooks.load(std::sync::atomic::Ordering::Relaxed) => {
                // Test: register a made-up player here as if they had just joined for the first time.
                let uuid = Self::uuid_arg(&r.arg);
                match uuid {
                    Some(u) if st.land.home_of(&u).is_none() => {
                        self.register(st, u, r.name.clone(), false);
                        vec![format!("Test: {} registered here.", r.name)]
                    }
                    Some(_) => vec!["Test: that player has a home already.".into()],
                    None => vec!["Test: give a uuid as 32 hex digits.".into()],
                }
            }
            "compact" => self.compact_locked(st),
            "snapshot" => self.start_snapshot(st),
            "rejoin" => self.rejoin(st),
            "snapshotstart" => {
                // The game saved the world: this is what it holds. Our own changes so far are in it.
                let mut covers = snapshot::parse_covers(&r.arg);
                covers.insert(self.home_id.clone(), st.next_seq - 1);
                st.snaps.making = Some((covers, hlc::wall_ms(), std::time::Instant::now()));
                return;
            }
            "snapshotmade" => self.snapshot_made(st, &r),
            "snapshotfailed" => {
                st.snaps.making = None;
                vec![format!("Making the world copy failed: {}", r.arg)]
            }
            "snapshotgot" => {
                if st.snaps.install.is_none() {
                    return;
                }
                st.snaps.set_install(None);
                vec!["The world copy is in place. This home now shares the world.".into()]
            }
            "maintenance" => vec![if st.paused { "Maintenance mode: on (frozen until contact is back).".into() } else { "Maintenance mode: off.".into() }],
            "list" => self.list(st),
            "retry" => match st.registry.find(&r.arg) {
                Ok(h) => {
                    let sha = plugins::hex(&st.registry.entries[&h].proposal.jar_sha256);
                    if st.installer.retry(&sha) {
                        vec!["It will be tried again at the next restart.".into()]
                    } else {
                        vec!["That plugin has not failed here.".into()]
                    }
                }
                Err(e) => vec![e],
            },
            other => vec![format!("Unknown plugin request {other}.")],
        };
        Self::notify(st, id, lines);
    }

    fn propose(&self, st: &mut State, r: &pb::PluginRequest) -> Vec<String> {
        if r.player_uuid.len() != 16 {
            return vec!["Proposals are made by an opped player (from the console: as <player>).".into()];
        }
        let now = hlc::wall_ms();
        let mut p = pb::PluginProposal {
            name: r.name.clone(),
            version: r.version.clone(),
            no_share: r.flag,
            proposed_by: self.home_id.clone(),
            expires_at: now + plugins::EXPIRY_MS,
            remove: r.remove,
            player_name: r.player_name.clone(),
            player_uuid: r.player_uuid.clone(),
            ..Default::default()
        };
        if r.remove {
            if !st.registry.active().iter().any(|(_, a)| a.name.eq_ignore_ascii_case(&r.name)) {
                return vec![format!("No approved plugin is called {}.", r.name)];
            }
        } else {
            let jar = std::path::PathBuf::from(&r.path);
            let (h, size) = match self.files.add(&jar) {
                Ok(x) => x,
                Err(e) => return vec![format!("Could not read {}: {e:#}", jar.display())],
            };
            p.jar_sha256 = h.to_vec();
            p.size = size;
            // An optional shared config beside the jar: <file>.config.yml
            let cfg = std::path::PathBuf::from(format!("{}.config.yml", r.path));
            if cfg.is_file() {
                match self.files.add(&cfg) {
                    Ok((c, _)) => p.config_sha256 = c.to_vec(),
                    Err(e) => return vec![format!("Could not read {}: {e:#}", cfg.display())],
                }
            }
        }
        let mut seed = self.home_id.as_bytes().to_vec();
        seed.extend_from_slice(&now.to_be_bytes());
        seed.extend_from_slice(&st.next_seq.to_be_bytes());
        p.proposal_id = sha2::Digest::finalize(<sha2::Sha256 as sha2::Digest>::new_with_prefix(&seed))[..16].to_vec();
        plugins::sign_proposal(&self.key, &mut p);
        let subject = plugins::subject(&p);
        let stamp = self.local_change(st, change::Body::Proposal(p.clone()), r.player_uuid.clone());
        st.registry.add_proposal(&stamp, p.clone());
        // Proposing counts as this home's yes vote, cast by the proposer.
        let mut v = pb::Vote {
            subject_sha256: subject.to_vec(),
            host_list_version: st.registry.host_list_version(),
            home_id: self.home_id.clone(),
            approve: true,
            player_uuid: r.player_uuid.clone(),
            player_name: r.player_name.clone(),
            ..Default::default()
        };
        plugins::sign_vote(&self.key, &mut v);
        let vs = self.local_change(st, change::Body::Vote(v.clone()), r.player_uuid.clone());
        let ev = st.registry.add_vote(&vs, v);
        let approved_now = ev.iter().any(|e| matches!(e, Event::Approved(_)));
        let short = plugins::short(&subject);
        let mut out = vec![format!(
            "Proposed {} as {short}. It needs a yes from {} of {} homes, cast by at least {} different opped players, within 7 days.",
            Self::title(&p), st.registry.majority(), st.registry.host_count(), plugins::MIN_PLAYERS
        )];
        out.push(format!("Your home voted yes. Others vote with /dirtblock vote {short} yes|no"));
        if approved_now {
            out.push("Approved already: it takes effect at each home's next restart.".into());
        }
        let ann = Self::describe(st, &Event::Proposed(subject));
        Self::notify(st, 0, ann);
        out
    }

    fn vote(&self, st: &mut State, r: &pb::PluginRequest) -> Vec<String> {
        if r.player_uuid.len() != 16 {
            return vec!["Votes are cast by an opped player (from the console: as <player>).".into()];
        }
        let id = match st.registry.find_any(&r.arg) {
            Ok((Kind::Plugin, h)) => h,
            Ok((Kind::Hosts, h)) => return self.vote_hosts(st, r, h),
            Ok((Kind::Clash, h)) => return self.vote_clash(st, r, h),
            Ok((Kind::Op, h)) => return self.vote_op(st, r, h),
            Err(e) => return vec![e],
        };
        let e = &st.registry.entries[&id];
        match &e.status {
            Status::Approved(_) => return vec!["That proposal is approved already; a change needs a new proposal.".into()],
            Status::Expired => return vec!["That proposal has expired; propose it again.".into()],
            _ => {}
        }
        let ev = self.cast_vote(st, &id, r.flag, r.player_uuid.clone(), r.player_name.clone());
        let mut out = vec![format!(
            "This home votes {} on {} ({}) for {}. {}",
            if r.flag { "yes" } else { "no" }, plugins::short(&id), Self::title(&st.registry.entries[&id].proposal),
            r.player_name, Self::tally(st, &id)
        )];
        for ev in ev {
            if matches!(ev, Event::Approved(_)) {
                let lines = Self::describe(st, &ev);
                Self::notify(st, 0, lines.clone());
                out.extend(lines);
            }
        }
        out
    }

    /// An op (or the console) asks to make a player an op at every home, or no longer one.
    /// /whitelist add|remove by an op or the console: on the shared whitelist at once.
    fn change_whitelist(&self, st: &mut State, r: &pb::PluginRequest) -> Vec<String> {
        if !r.player_uuid.is_empty() && !st.registry.ops.is_op(&r.player_uuid) {
            return vec!["Only ops on the shared op list can change the shared whitelist.".into()];
        }
        let mut done = Vec::new();
        let mut ev = Vec::new();
        for (on, list) in [(true, &r.ops), (false, &r.removed)] {
            for e in list.iter().filter(|e| e.player_uuid.len() == 16) {
                let mut c = pb::WhitelistChange {
                    player: Some(pb::OpEntry { home_id: String::new(), ..e.clone() }), on, home_id: self.home_id.clone(),
                    by_uuid: r.player_uuid.clone(), by_name: r.player_name.clone(),
                    nonce: st.next_seq.to_be_bytes().to_vec(), ..Default::default()
                };
                crate::ops::sign_wl(&self.key, &mut c);
                let stamp = self.local_change(st, change::Body::Wl(c.clone()), r.player_uuid.clone());
                ev.extend(st.registry.add_wl(&stamp, c));
                done.push(format!("{} {}", if on { "added" } else { "removed" }, e.player_name));
            }
        }
        tracing::info!(by = %r.player_name, changes = %done.join(", "), "shared whitelist changed");
        self.on_events(st, ev);
        if done.is_empty() {
            return vec![];
        }
        vec![format!("Shared whitelist, at every home: {}.", done.join(", "))]
    }

    /// Bans, game rules, difficulty, world border or spawn changed by an op or the console: at every home at once.
    fn change_settings(&self, st: &mut State, r: &pb::PluginRequest) -> Vec<String> {
        if !r.player_uuid.is_empty() && !st.registry.ops.is_op(&r.player_uuid) {
            return vec!["Only ops on the shared op list can change settings shared by every home.".into()];
        }
        let settings: Vec<pb::Setting> = r
            .settings
            .iter()
            .filter(|x| !x.key.is_empty() && st.registry.ops.settings.get(&x.key).map(String::as_str).unwrap_or("") != x.value)
            .cloned()
            .collect();
        if settings.is_empty() {
            return vec![];
        }
        let mut c = pb::SettingChange {
            settings: settings.clone(), home_id: self.home_id.clone(), by_uuid: r.player_uuid.clone(), by_name: r.player_name.clone(),
            nonce: st.next_seq.to_be_bytes().to_vec(), ..Default::default()
        };
        crate::ops::sign_set(&self.key, &mut c);
        let stamp = self.local_change(st, change::Body::Set(c.clone()), r.player_uuid.clone());
        let ev = st.registry.add_set(&stamp, c);
        let what: Vec<String> = settings.iter().map(describe_setting).collect();
        tracing::info!(by = %r.player_name, changes = %what.join(", "), "shared settings changed");
        self.on_events(st, ev);
        vec![format!("At every home: {}.", what.join(", "))]
    }

    fn propose_op(&self, st: &mut State, r: &pb::PluginRequest) -> Vec<String> {
        let Some(target) = r.ops.first() else { return vec!["Name a player.".into()] };
        if target.player_uuid.len() != 16 {
            return vec![format!("{} has never played here, so their id is not known.", target.player_name)];
        }
        let ops = &st.registry.ops;
        if !r.player_uuid.is_empty() && !ops.is_op(&r.player_uuid) {
            return vec!["Only ops on the shared op list can ask for that.".into()];
        }
        if r.flag && ops.is_op(&target.player_uuid) {
            return vec![format!("{} is an op already.", target.player_name)];
        }
        if !r.flag && !ops.is_op(&target.player_uuid) {
            return vec![format!("{} is not an op.", target.player_name)];
        }
        if let Some((h, _)) = ops.props.iter().find(|(_, p)| {
            p.status == crate::ops::Status::Pending && p.proposal.op == r.flag
                && p.proposal.player.as_ref().is_some_and(|e| e.player_uuid == target.player_uuid)
        }) {
            return vec![format!("That vote is open already: /dirtblock vote {} yes|no", plugins::short(h))];
        }
        // An op plays at their registered home; their votes come from there.
        let mut entry = target.clone();
        entry.home_id = st.land.home_of(&target.player_uuid).map(|h| h.home_id.clone()).unwrap_or_else(|| self.home_id.clone());
        let now = hlc::wall_ms();
        let mut p = pb::OpProposal {
            player: Some(entry), op: r.flag, proposed_by: self.home_id.clone(),
            by_uuid: r.player_uuid.clone(), by_name: r.player_name.clone(),
            expires_at: now + plugins::EXPIRY_MS, nonce: st.next_seq.to_be_bytes().to_vec(), ..Default::default()
        };
        crate::ops::sign_proposal(&self.key, &mut p);
        let id = crate::ops::subject(&p);
        let stamp = self.local_change(st, change::Body::Op(p.clone()), r.player_uuid.clone());
        let mut ev = st.registry.add_op(&stamp, p);
        if !r.player_uuid.is_empty() && st.registry.ops.props[&id].status == crate::ops::Status::Pending {
            ev.extend(self.cast_vote(st, &id, true, r.player_uuid.clone(), r.player_name.clone()));
        }
        let prop = &st.registry.ops.props[&id];
        let mut out = vec![if prop.status == crate::ops::Status::Approved {
            format!("Done: {}.", prop.what())
        } else {
            format!(
                "Asked the ops to {} ({}). {}",
                prop.what(), prop.tally(),
                if r.player_uuid.is_empty() { "The console does not vote." } else { "You voted yes." }
            )
        }];
        // Tell everyone else; our own reply already says it.
        let ev: Vec<Event> = ev.into_iter().filter(|e| !matches!(e, Event::Op(crate::ops::Event::Voted(_)))).collect();
        if ev.iter().any(|e| matches!(e, Event::Op(crate::ops::Event::Approved(_)))) {
            out.clear();
        }
        self.on_events(st, ev);
        out
    }

    fn vote_op(&self, st: &mut State, r: &pb::PluginRequest, id: plugins::Hash) -> Vec<String> {
        if !st.registry.ops.is_op(&r.player_uuid) {
            return vec!["Only ops on the shared op list vote on ops.".into()];
        }
        let p = &st.registry.ops.props[&id];
        match p.status {
            crate::ops::Status::Approved => return vec!["That vote has passed already.".into()],
            crate::ops::Status::Expired => return vec!["That vote has expired; ask again.".into()],
            _ => {}
        }
        if p.proposal.player.as_ref().is_some_and(|e| e.player_uuid == r.player_uuid) {
            return vec!["You do not vote on your own op.".into()];
        }
        let ev = self.cast_vote(st, &id, r.flag, r.player_uuid.clone(), r.player_name.clone());
        let p = &st.registry.ops.props[&id];
        let mut out = vec![format!("You voted {} on {} ({}): {}", if r.flag { "yes" } else { "no" }, plugins::short(&id), p.what(), p.tally())];
        if ev.iter().any(|e| matches!(e, Event::Op(crate::ops::Event::Approved(_)))) {
            out.clear();
        }
        let ev: Vec<Event> = ev.into_iter().filter(|e| !matches!(e, Event::Op(crate::ops::Event::Voted(_)))).collect();
        self.on_events(st, ev);
        out
    }

    fn list(&self, st: &State) -> Vec<String> {
        let mut out = Vec::new();
        let mut entries: Vec<_> = st.registry.entries.iter().collect();
        entries.sort_by(|a, b| hlc::cmp(&a.1.stamp, &b.1.stamp));
        if entries.is_empty() {
            out.push("No plugin proposals.".into());
        }
        let active: std::collections::HashSet<&plugins::Hash> = st.registry.active().into_iter().map(|(h, _)| h).collect();
        for (h, e) in entries {
            let p = &e.proposal;
            let status = match &e.status {
                Status::Approved(_) if active.contains(h) => "approved".to_string(),
                Status::Approved(_) => "approved, since replaced".to_string(),
                Status::Rejected => "rejected".to_string(),
                Status::Expired => "expired".to_string(),
                Status::Pending if hlc::wall_ms() > p.expires_at => "expired".to_string(),
                Status::Pending => format!("pending: {}", Self::tally(st, h)),
            };
            let sha = plugins::hex(&p.jar_sha256);
            let mut here = Vec::new();
            if !p.remove {
                if st.installer.skipped(&p.name) { here.push("skipped here"); }
                if st.installer.is_failed(&sha) { here.push("FAILED here"); }
                if st.installer.state.current.iter().any(|i| i.sha == sha) { here.push("installed here"); }
                let have = if p.no_share {
                    <plugins::Hash>::try_from(p.jar_sha256.as_slice()).ok()
                        .and_then(|j| install::find_by_hash(&self.files, st.installer.propose_dir().as_deref(), &j)).is_some()
                } else {
                    <plugins::Hash>::try_from(p.jar_sha256.as_slice()).is_ok_and(|j| self.files.has(&j))
                };
                if !have { here.push(if p.no_share { "jar not supplied here" } else { "downloading" }); }
            }
            out.push(format!(
                "{} {} by {}@{} - {}{}",
                plugins::short(h), Self::title(p), p.player_name, p.proposed_by, status,
                if here.is_empty() { String::new() } else { format!(" [{}]", here.join(", ")) }
            ));
        }
        if !st.installer.enabled() {
            out.push("This home's sync service has no game_dir set, so it installs nothing.".into());
        }
        let mut clashes: Vec<_> = st.registry.clashes.iter().collect();
        clashes.sort_by(|a, b| hlc::cmp(&a.1.stamp, &b.1.stamp));
        for (h, e) in clashes {
            let status = match &e.status {
                Status::Approved(_) => "approved".to_string(),
                Status::Rejected => "rejected".to_string(),
                Status::Pending if hlc::wall_ms() > e.proposal.expires_at => "expired".to_string(),
                Status::Expired => "expired".to_string(),
                Status::Pending => format!("pending: {}", Self::clash_tally(st, h)),
            };
            out.push(format!(
                "{} clash at {}: put back {} by {}@{} - {status}",
                plugins::short(h), Self::clash_where(&e.proposal), e.proposal.restore_state, e.proposal.player_name, e.proposal.proposed_by
            ));
        }
        out
    }

    fn clash_where(p: &pb::ClashProposal) -> String {
        format!("{} {} {} ({})", p.x, p.y, p.z, p.dimension)
    }

    fn clash_tally(st: &State, id: &plugins::Hash) -> String {
        let (yes, no) = st.registry.clash_tally(id);
        format!("{yes}/{} hosts yes ({} needed), {no} no", st.registry.host_count(), st.registry.majority())
    }

    /// An op asks the hosts to put back the earlier side of a long-split clash.
    fn propose_clash(&self, st: &mut State, r: &pb::PluginRequest) -> Vec<String> {
        if r.player_uuid.len() != 16 {
            return vec!["Proposals are made by an opped player (from the console: as <player>).".into()];
        }
        if !st.registry.is_host(self.key.public().as_bytes()) {
            return vec!["Only a host home can propose this.".into()];
        }
        let Some(c) = &r.clash else { return vec!["No clash given.".into()] };
        if c.standing.is_none() || c.restore_state.is_empty() {
            return vec!["No clash given.".into()];
        }
        let mut p = pb::ClashProposal {
            proposed_by: self.home_id.clone(),
            expires_at: hlc::wall_ms() + plugins::EXPIRY_MS,
            player_name: r.player_name.clone(),
            player_uuid: r.player_uuid.clone(),
            ..c.clone()
        };
        plugins::sign_clash(&self.key, &mut p);
        let id = plugins::clash_subject(&p);
        if let Some((h, _)) = st.registry.clashes.iter().find(|(_, e)| {
            let q = &e.proposal;
            q.dimension == p.dimension && q.x == p.x && q.y == p.y && q.z == p.z && q.standing == p.standing && q.restore_state == p.restore_state
        }) {
            return vec![format!("That is proposed already as {}. Vote with /dirtblock vote {} yes|no", plugins::short(h), plugins::short(h))];
        }
        let stamp = self.local_change(st, change::Body::Clash(p.clone()), r.player_uuid.clone());
        let mut events = st.registry.add_clash(&stamp, p.clone());
        // Proposing counts as this home's yes.
        events.extend(self.cast_vote(st, &id, true, r.player_uuid.clone(), r.player_name.clone()));
        let approved = events.iter().any(|e| matches!(e, Event::ClashApproved(_)));
        let mut out = vec![format!(
            "Proposed putting back {} at {} as {}. It needs a yes from {} of {} hosts within 7 days; your home voted yes.",
            p.restore_state, Self::clash_where(&p), plugins::short(&id), st.registry.majority(), st.registry.host_count()
        )];
        if approved {
            out.push("Approved already: the block goes back now.".into());
        } else {
            out.push(format!("Other hosts vote with /dirtblock vote {} yes|no", plugins::short(&id)));
        }
        let ann: Vec<Event> = events.into_iter().filter(|e| !matches!(e, Event::ClashVoted(_))).collect();
        self.on_events(st, ann);
        out
    }

    fn vote_clash(&self, st: &mut State, r: &pb::PluginRequest, id: plugins::Hash) -> Vec<String> {
        if !st.registry.is_host(self.key.public().as_bytes()) {
            return vec!["Only host homes vote on clashes.".into()];
        }
        match &st.registry.clashes[&id].status {
            Status::Approved(_) => return vec!["That clash vote has passed already.".into()],
            Status::Rejected => return vec!["That clash vote was turned down.".into()],
            _ if hlc::wall_ms() > st.registry.clashes[&id].proposal.expires_at => return vec!["That clash vote has expired.".into()],
            _ => {}
        }
        let ev = self.cast_vote(st, &id, r.flag, r.player_uuid.clone(), r.player_name.clone());
        let out = vec![format!(
            "This home votes {} on clash {} ({}) for {}. {}",
            if r.flag { "yes" } else { "no" }, plugins::short(&id), Self::clash_where(&st.registry.clashes[&id].proposal),
            r.player_name, Self::clash_tally(st, &id)
        )];
        let ann: Vec<Event> = ev.into_iter().filter(|e| matches!(e, Event::ClashApproved(_))).collect();
        self.on_events(st, ann);
        out
    }

    // ---- Hosts, invites and joining ----

    /// Make, sign, save and count a proposal for the next host list.
    fn propose_hosts(&self, st: &mut State, hosts_next: Vec<pb::Host>, invite: Vec<u8>, reason: String, player: Vec<u8>) -> plugins::Hash {
        let cur = st.registry.book.current();
        let mut l = pb::HostList {
            version: cur.version + 1,
            hosts: hosts_next,
            previous_sha256: hosts::list_hash(cur).to_vec(),
            proposed_by: self.home_id.clone(),
            expires_at: hlc::wall_ms() + hosts::EXPIRY_MS,
            invite_sha256: invite,
            reason,
            ..Default::default()
        };
        hosts::sign_list(&self.key, &mut l);
        let id = hosts::list_hash(&l);
        let stamp = self.local_change(st, change::Body::Hosts(l.clone()), player);
        let ev = st.registry.add_host_list(&stamp, l);
        self.on_events(st, ev);
        id
    }

    fn invite(&self, st: &mut State, r: &pb::PluginRequest) -> Vec<String> {
        if r.player_uuid.len() != 16 {
            return vec!["Invites are made by an opped player (from the console: as <player>).".into()];
        }
        if !st.registry.is_host(self.key.public().as_bytes()) {
            return vec!["This home is not a host, so it cannot invite.".into()];
        }
        let secret: [u8; hosts::SECRET_LEN] = {
            let k = SecretKey::generate(); // 32 random bytes from the OS
            k.to_bytes()[..hosts::SECRET_LEN].try_into().unwrap()
        };
        let mut inv = pb::Invite {
            secret_sha256: hosts::secret_hash(&secret).to_vec(),
            expires_at: hlc::wall_ms() + hosts::INVITE_MS,
            by_home: self.home_id.clone(),
            player_uuid: r.player_uuid.clone(),
            player_name: r.player_name.clone(),
            ..Default::default()
        };
        hosts::sign_invite(&self.key, &mut inv);
        let stamp = self.local_change(st, change::Body::Invite(inv.clone()), r.player_uuid.clone());
        let ev = st.registry.add_invite(&stamp, inv);
        self.on_events(st, ev);
        // This home first, then up to two hosts linked now, so the new home finds someone awake.
        let parse = |a: &[String]| a.iter().filter_map(|s| s.parse().ok()).collect::<Vec<std::net::SocketAddr>>();
        let mut entries = vec![(self.key.public(), parse(&self.announce))];
        let linked = self.links.lock().unwrap().mine.clone();
        for h in &st.registry.book.current().hosts {
            if entries.len() >= 3 || h.public_key == self.key.public().as_bytes() || !linked.contains(&h.home_id) {
                continue;
            }
            if let Ok(k) = <[u8; 32]>::try_from(h.public_key.as_slice()).map_err(|_| ()).and_then(|b| PublicKey::from_bytes(&b).map_err(|_| ())) {
                entries.push((k, parse(&h.addrs)));
            }
        }
        let code = hosts::encode_code(&hosts::Code { secret: secret.to_vec(), hosts: entries });
        let mut lines = vec![
            format!("Invite made for 24 hours, for one home. On the new home's server console, run:"),
            format!("Join code: /dirtblock join {code}"),
            "Then the hosts vote; once more than half say yes, the new home downloads a copy of the world and starts sharing.".into(),
        ];
        // The new home starts from the newest copy: make one if ours is over a day old.
        let fresh = st.snaps.newest().is_some_and(|i| hlc::wall_ms() - i.made_at_ms < 24 * 3600 * 1000);
        if !fresh && st.game.is_some() && st.snaps.making.is_none() {
            lines.extend(self.start_snapshot(st));
        }
        lines
    }

    fn join(&self, st: &mut State, r: &pb::PluginRequest) -> Vec<String> {
        let code = r.arg.trim().to_string();
        let Some(c) = hosts::decode_code(&code) else {
            return vec!["That is not a join code (check for a missing piece).".into()];
        };
        if st.registry.host_count() > 1 {
            return vec!["This home is already sharing with other hosts; a home joins only one group.".into()];
        }
        if let Err(e) = std::fs::write(self.data_dir.join("join.code"), &code) {
            return vec![format!("Could not save the join code: {e}")];
        }
        self.join_tx.send_replace(Some(code));
        vec![format!(
            "Asking {} host{} to let this home join. The hosts must vote; this home starts sharing once they approve.",
            c.hosts.len(), if c.hosts.len() == 1 { "" } else { "s" }
        )]
    }

    fn unhost(&self, st: &mut State, r: &pb::PluginRequest) -> Vec<String> {
        if r.player_uuid.len() != 16 {
            return vec!["Host changes are proposed by an opped player (from the console: as <player>).".into()];
        }
        let name = r.arg.trim();
        let cur = st.registry.book.current().clone();
        let Some(gone) = cur.hosts.iter().find(|h| h.home_id.eq_ignore_ascii_case(name) || plugins::hex(&h.public_key).starts_with(&name.to_lowercase())) else {
            return vec![format!("No host is called {name}. /dirtblock hosts lists them.")];
        };
        if gone.public_key == self.key.public().as_bytes() {
            return vec!["A home cannot propose removing itself; ask another host to.".into()];
        }
        let reason = format!("remove {} (proposed by {})", hosts::name(gone), r.player_name);
        let rest: Vec<pb::Host> = cur.hosts.iter().filter(|h| h.public_key != gone.public_key).cloned().collect();
        if let Some(b) = st.registry.book.backing(self.key.public().as_bytes()) {
            return vec![format!("This home's yes already backs host list {}; vote no on it first.", plugins::short(&b))];
        }
        let id = self.propose_hosts(st, rest, vec![], reason, r.player_uuid.clone());
        let ev = self.cast_vote(st, &id, true, r.player_uuid.clone(), r.player_name.clone());
        self.on_events(st, ev);
        vec![format!("Proposed host list {} without {}. This home voted yes; {}", plugins::short(&id), hosts::name(gone), Self::host_tally(st, &id))]
    }

    fn vote_hosts(&self, st: &mut State, r: &pb::PluginRequest, id: plugins::Hash) -> Vec<String> {
        match st.registry.book.status(&id) {
            hosts::Status::Approved => return vec!["That host list is approved already.".into()],
            hosts::Status::Dead => return vec!["That host list can no longer pass (another was approved, or its invite was used).".into()],
            hosts::Status::Expired => return vec!["That host list proposal has expired.".into()],
            _ => {}
        }
        if r.flag {
            if let Some(b) = st.registry.book.backing(self.key.public().as_bytes()) {
                if b != id {
                    return vec![format!("This home's yes already backs host list {}; a host backs one at a time. Vote no on it first.", plugins::short(&b))];
                }
            }
        }
        let reason = st.registry.book.proposals[&id].list.reason.clone();
        let ev = self.cast_vote(st, &id, r.flag, r.player_uuid.clone(), r.player_name.clone());
        let approved = ev.iter().any(|e| matches!(e, Event::HostsChanged(_)));
        self.on_events(st, ev);
        let mut out = vec![format!(
            "This home votes {} on host list {} ({}) for {}. {}",
            if r.flag { "yes" } else { "no" }, plugins::short(&id), reason, r.player_name,
            if approved { "Approved.".to_string() } else { Self::host_tally(st, &id) }
        )];
        if approved {
            out.push(format!("Hosts: {}.", Self::host_names(st.registry.book.current())));
        }
        out
    }

    fn hosts_list(&self, st: &State) -> Vec<String> {
        let cur = st.registry.book.current();
        let linked = self.links.lock().unwrap().mine.clone();
        let me = self.key.public();
        let names: Vec<String> = cur.hosts.iter().map(|h| {
            let n = hosts::name(h);
            if h.public_key == me.as_bytes() { format!("{n} (this home)") }
            else if linked.contains(&h.home_id) { format!("{n} (linked)") }
            else { format!("{n} (not linked)") }
        }).collect();
        let mut out = vec![format!("Host list version {}: {}.", cur.version, names.join(", "))];
        let mut open: Vec<_> = st.registry.book.proposals.iter().filter(|(h, _)| st.registry.book.status(h) == hosts::Status::Pending).collect();
        open.sort_by(|a, b| hlc::cmp(&a.1.stamp, &b.1.stamp));
        for (h, e) in open {
            out.push(format!("Proposal {} ({}): {}", plugins::short(h), e.list.reason, Self::host_tally(st, h)));
        }
        if let Some(code) = self.join_tx.borrow().as_ref() {
            out.push(format!("Joining with code {}…; waiting for the hosts' vote.", &code[..code.len().min(12)]));
        }
        out
    }

    /// A home not on the host list connected and showed an invite. Ok means: keep it waiting while
    /// the hosts vote (a proposal to add it exists, made here if needed).
    pub fn guest_hello(&self, key: EndpointId, hello: &pb::Hello) -> Result<(), String> {
        let mut st = self.state.lock().unwrap();
        if st.registry.is_host(key.as_bytes()) {
            return Ok(());
        }
        if hello.invite.len() != hosts::SECRET_LEN {
            return Err("not on the host list".into());
        }
        if hello.protocol != crate::peers::PROTOCOL {
            return Err(format!("speaks protocol {}, this home {}", hello.protocol, crate::peers::PROTOCOL));
        }
        let ih = hosts::secret_hash(&hello.invite);
        let (inv, existing) = st.registry.book.usable_invite(&ih, hlc::wall_ms())?;
        if let Some(e) = existing {
            return if e.list.hosts.iter().any(|h| h.public_key == key.as_bytes()) {
                Ok(())
            } else {
                Err("that invite was used by another home already".into())
            };
        }
        let id = hello.home_id.trim();
        if let Err(e) = crate::config::check_home_id(id) {
            return Err(format!("the joining home's name will not do: {e}"));
        }
        let taken = id == self.home_id
            || st.registry.book.current().hosts.iter().any(|h| h.home_id.eq_ignore_ascii_case(id))
            || self.links.lock().unwrap().mine.iter().any(|h| h.eq_ignore_ascii_case(id));
        if taken {
            return Err(format!("a host is already called {id}; pick another home_id"));
        }
        let reason = format!("join {id} (invited by {}@{})", inv.player_name, inv.by_home);
        let mut next = st.registry.book.current().hosts.clone();
        next.push(pb::Host { home_id: id.to_string(), public_key: key.as_bytes().to_vec(), addrs: hello.addrs.clone() });
        let pid = self.propose_hosts(&mut st, next, ih.to_vec(), reason, vec![]);
        tracing::info!(home = %id, proposal = %plugins::short(&pid), "a home asks to join");
        Ok(())
    }

    pub fn guest_state(&self, key: EndpointId) -> GuestState {
        let st = self.state.lock().unwrap();
        let book = &st.registry.book;
        if book.is_host(key.as_bytes()) {
            return GuestState::Approved;
        }
        let open = book.proposals.iter().any(|(h, e)| {
            e.list.hosts.iter().any(|x| x.public_key == key.as_bytes()) && book.status(h) == hosts::Status::Pending
        });
        if open { GuestState::Waiting } else { GuestState::Refused("the hosts did not approve this home".into()) }
    }

    /// The approved host lists, for a home whose join was approved.
    pub fn welcome(&self) -> Envelope {
        let st = self.state.lock().unwrap();
        Envelope { body: Some(Body::Welcome(pb::HostHistory { lists: st.registry.book.history().to_vec() })) }
    }

    /// This home's join was approved: take the host lists from a host named in the code.
    pub fn welcomed(&self, from: EndpointId, h: pb::HostHistory) -> Result<(), String> {
        let Some(code) = self.join_tx.borrow().clone() else { return Err("not joining".into()) };
        let c = hosts::decode_code(&code).ok_or("bad join code")?;
        if !c.hosts.iter().any(|(k, _)| *k == from) {
            return Err("sent by a home not named in the join code".into());
        }
        let Some(last) = h.lists.last() else { return Err("empty host list".into()) };
        if !last.hosts.iter().any(|x| x.public_key == self.key.public().as_bytes()) {
            return Err("the host list does not include this home yet".into());
        }
        // Each list must follow from the one before it.
        for w in h.lists.windows(2) {
            if w[1].version != w[0].version + 1 || w[1].previous_sha256 != hosts::list_hash(&w[0])[..] {
                return Err("the host lists do not follow on from each other".into());
            }
        }
        let mut st = self.state.lock().unwrap();
        let mut reg = Registry::new(HostBook::from_history(h.lists));
        // Anything already in this home's log is counted again under the new lists.
        if let Ok(all) = st.store.missing(&HashMap::new(), None, None) {
            for c in all {
                let Some(s) = c.stamp.clone() else { continue };
                match c.body {
                    Some(change::Body::Proposal(p)) => drop(reg.add_proposal(&s, p)),
                    Some(change::Body::Clash(p)) => drop(reg.add_clash(&s, p)),
                    Some(change::Body::Vote(v)) => drop(reg.add_vote(&s, v)),
                    Some(change::Body::OpSeed(x)) => drop(reg.add_op_seed(&s, x)),
                    Some(change::Body::Op(p)) => drop(reg.add_op(&s, p)),
                    Some(change::Body::WlSeed(x)) => drop(reg.add_wl_seed(&s, x)),
                    Some(change::Body::Wl(c)) => drop(reg.add_wl(&s, c)),
                    Some(change::Body::SetSeed(x)) => drop(reg.add_set_seed(&s, x)),
                    Some(change::Body::Set(c)) => drop(reg.add_set(&s, c)),
                    Some(change::Body::Hosts(l)) => drop(reg.add_host_list(&s, l)),
                    Some(change::Body::Invite(i)) => drop(reg.add_invite(&s, i)),
                    _ => {}
                }
            }
        }
        st.registry = reg;
        Self::save_hosts(&st, &self.data_dir);
        let _ = std::fs::remove_file(self.data_dir.join("join.code"));
        let cur = st.registry.book.current().clone();
        Self::notify(&mut st, 0, vec![format!("This home has joined. Hosts: {}. Asking them for a copy of the world.", Self::host_names(&cur))]);
        // From here on, wait for a world copy instead of catching up (crate::snapshot).
        st.snaps.set_joining(Some(None));
        st.snap_asked = None;
        drop(st);
        self.join_tx.send_replace(None);
        self.hosts_tx.send_replace(cur.hosts);
        Ok(())
    }

    /// A join attempt failed: tell the ops here.
    /// A host gave an answer that asking again will not change: forget the code.
    pub fn join_give_up(&self, line: String) {
        let _ = std::fs::remove_file(self.data_dir.join("join.code"));
        self.join_tx.send_replace(None);
        self.join_note(line);
    }

    pub fn join_note(&self, line: String) {
        let mut st = self.state.lock().unwrap();
        Self::notify(&mut st, 0, vec![line]);
    }

    // ---- Player homes and protected areas ----

    fn uuid_arg(s: &str) -> Option<Vec<u8>> {
        let h: String = s.chars().filter(|c| *c != '-').collect();
        if h.len() != 32 {
            return None;
        }
        (0..16).map(|i| u8::from_str_radix(&h[i * 2..i * 2 + 2], 16).ok()).collect()
    }

    fn player_label(r: &pb::PlayerHome) -> String {
        if r.player_name.is_empty() { plugins::hex(&r.player_uuid)[..8].to_string() } else { r.player_name.clone() }
    }

    /// Record that `uuid` belongs to this home (first join, or an accepted move), and share it.
    fn register(&self, st: &mut State, uuid: Vec<u8>, name: String, moved: bool) {
        let mut r = pb::PlayerHome { player_uuid: uuid.clone(), home_id: self.home_id.clone(), moved, player_name: name, ..Default::default() };
        land::sign_home(&self.key, &mut r);
        let stamp = self.local_change(st, change::Body::Registration(r.clone()), uuid);
        tracing::info!(player = %Self::player_label(&r), moved, "player registered to this home");
        if st.land.add_home(&stamp, r) {
            self.send_homes(st);
        }
    }

    /// Hand the game server every player's home.
    fn send_homes(&self, st: &mut State) {
        let homes = pb::PlayerHomes { homes: st.land.homes(), self_home: self.home_id.clone() };
        Self::send_game(st, &Envelope { body: Some(Body::Homes(homes)) });
    }

    /// Work out which areas are sealed and walled here, and tell the game server when that changes.
    /// An area is sealed while its home is not linked to this one or has not caught us up yet; the
    /// wall follows 30 seconds later. This home's own area is never sealed here.
    pub fn refresh_areas(&self) {
        let mut st = self.state.lock().unwrap();
        let keys: Vec<Vec<u8>> = st.registry.book.current_keys().iter().cloned().collect();
        let areas = st.land.areas(&keys);
        let now = std::time::Instant::now();
        let mut notes = Vec::new();
        let out: Vec<pb::Area> = {
            let mut l = self.links.lock().unwrap();
            let mut sealed_now = HashMap::new();
            let out = areas
                .iter()
                .map(|a| {
                    let open = a.home_id == self.home_id || (l.mine.contains(&a.home_id) && l.caught_up.contains(&a.home_id));
                    let mut walled = false;
                    if !open {
                        let since = *l.sealed.get(&a.home_id).unwrap_or(&now);
                        walled = now.duration_since(since) >= WALL_AFTER;
                        sealed_now.insert(a.home_id.clone(), since);
                    }
                    pb::Area { home_id: a.home_id.clone(), dimension: a.dimension.clone(), x1: a.x1, z1: a.z1, x2: a.x2, z2: a.z2, sealed: !open, walled }
                })
                .collect();
            for h in sealed_now.keys() {
                if !l.sealed.contains_key(h) {
                    notes.push(format!("{h} is unreachable: its protected area is sealed here (a wall follows in 30 seconds)."));
                }
            }
            for h in l.sealed.keys() {
                if !sealed_now.contains_key(h) && areas.iter().any(|a| &a.home_id == h) {
                    notes.push(format!("{h} is back and its changes are in: its protected area is open again."));
                }
            }
            l.sealed = sealed_now;
            out
        };
        for n in &notes {
            tracing::info!("{n}");
        }
        if out != st.areas_sent {
            st.areas_sent = out.clone();
            Self::send_game(&mut st, &Envelope { body: Some(Body::Areas(pb::Areas { areas: out })) });
        }
        if !notes.is_empty() {
            Self::notify(&mut st, 0, notes);
        }
    }

    fn host_check(&self, st: &State, what: &str) -> Option<String> {
        if st.registry.is_host(self.key.public().as_bytes()) { None } else { Some(format!("This home is not a host, so it cannot {what}.")) }
    }

    /// `claim <dimension> <x1> <z1> <x2> <z2>`, worked out by the game server from the op's position.
    fn claim(&self, st: &mut State, r: &pb::PluginRequest) -> Vec<String> {
        if let Some(e) = self.host_check(st, "claim an area") {
            return vec![e];
        }
        let p: Vec<&str> = r.arg.split_whitespace().collect();
        let nums: Vec<i32> = p.iter().skip(1).filter_map(|v| v.parse().ok()).collect();
        if p.len() != 5 || nums.len() != 4 {
            return vec!["Usage: claim <dimension> <x1> <z1> <x2> <z2>".into()];
        }
        let (x1, x2) = (nums[0].min(nums[2]), nums[0].max(nums[2]));
        let (z1, z2) = (nums[1].min(nums[3]), nums[1].max(nums[3]));
        if x2 - x1 + 1 > MAX_AREA || z2 - z1 + 1 > MAX_AREA {
            return vec![format!("That is too big: an area is at most {MAX_AREA} blocks across.")];
        }
        let keys: Vec<Vec<u8>> = st.registry.book.current_keys().iter().cloned().collect();
        if let Some(other) = st.land.clash(&keys, self.key.public().as_bytes(), p[0], x1, z1, x2, z2) {
            return vec![format!("That overlaps {other}'s protected area; pick a spot clear of it.")];
        }
        let mut c = pb::Claim { home_id: self.home_id.clone(), dimension: p[0].to_string(), x1, z1, x2, z2, ..Default::default() };
        land::sign_claim(&self.key, &mut c);
        let stamp = self.local_change(st, change::Body::Claim(c.clone()), r.player_uuid.clone());
        st.land.add_claim(&stamp, c);
        let replaced = st.areas_sent.iter().any(|a| a.home_id == self.home_id);
        let ann = format!("{} claimed a protected area in {}: x {x1}..{x2}, z {z1}..{z2}.", self.home_id, p[0]);
        Self::notify(st, 0, vec![ann]);
        vec![if replaced { "Claimed; it replaces this home's earlier area.".into() } else { "Claimed.".into() }]
    }

    fn unclaim(&self, st: &mut State, r: &pb::PluginRequest) -> Vec<String> {
        if let Some(e) = self.host_check(st, "release an area") {
            return vec![e];
        }
        let keys: Vec<Vec<u8>> = st.registry.book.current_keys().iter().cloned().collect();
        let me = self.key.public().as_bytes().to_vec();
        if !st.land.areas(&keys).iter().any(|a| a.home_key == me) {
            return vec!["This home has no protected area.".into()];
        }
        let mut c = pb::Claim { home_id: self.home_id.clone(), release: true, ..Default::default() };
        land::sign_claim(&self.key, &mut c);
        let stamp = self.local_change(st, change::Body::Claim(c.clone()), r.player_uuid.clone());
        st.land.add_claim(&stamp, c);
        vec!["This home's protected area is released.".into()]
    }

    fn areas_list(&self, st: &mut State) -> Vec<String> {
        let keys: Vec<Vec<u8>> = st.registry.book.current_keys().iter().cloned().collect();
        let areas = st.land.areas(&keys);
        if areas.is_empty() {
            return vec!["No home has a protected area.".into()];
        }
        let sealed = self.links.lock().unwrap().sealed.clone();
        let now = std::time::Instant::now();
        areas
            .iter()
            .map(|a| {
                let state = match sealed.get(&a.home_id) {
                    None => "open".to_string(),
                    Some(t) if now.duration_since(*t) >= WALL_AFTER => "sealed, walled".into(),
                    Some(_) => "sealed".into(),
                };
                let n = st.land.homes().iter().filter(|h| h.home_id == a.home_id).count();
                format!("{}: {} x {}..{}, z {}..{} ({state}; {n} registered players)", a.home_id, a.dimension, a.x1, a.x2, a.z1, a.z2)
            })
            .collect()
    }

    fn home_line(&self, st: &mut State, r: &pb::PluginRequest) -> Vec<String> {
        let who = if r.player_name.is_empty() { "That player".to_string() } else { r.player_name.clone() };
        match st.land.home_of(&r.player_uuid) {
            Some(h) => vec![format!("{who}'s home is {}.", h.home_id)],
            None => vec![format!("{who} has no home yet.")],
        }
    }

    /// `/reregister [home]`, confirmed in the game: ask the new home to take the player.
    fn reregister(&self, st: &mut State, r: &pb::PluginRequest) -> Vec<String> {
        if r.player_uuid.len() != 16 {
            return vec!["Only a player can move their own home.".into()];
        }
        let to = if r.arg.is_empty() { self.home_id.clone() } else { r.arg.clone() };
        let from = st.land.home_of(&r.player_uuid).map(|h| h.home_id.clone()).unwrap_or_default();
        if from == to {
            return vec![format!("Your home is {to} already.")];
        }
        let m = pb::MoveAsk { player_uuid: r.player_uuid.clone(), player_name: r.player_name.clone(), to_home: to.clone(), from_home: from, hops: 0 };
        if to == self.home_id {
            let lines = self.move_asked(st, m);
            Self::notify(st, 0, lines);
        } else {
            if !st.registry.book.current().hosts.iter().any(|h| h.home_id == to) {
                return vec![format!("No home is called {to}.")];
            }
            let reach = {
                let l = self.links.lock().unwrap();
                l.mine.contains(&to) || l.mine.iter().any(|h| l.theirs.get(h).is_some_and(|t| t.contains(&to)))
            };
            if !reach {
                return vec![format!("{to} cannot be reached right now; the new home must be online to accept.")];
            }
            self.send_peers(None, Lane::Reliable, &Envelope { body: Some(Body::MoveAsk(m)) });
        }
        vec![format!("Asked {to} to take you. Its host accepts in the game; until then your home stays as it is.")]
    }

    fn move_asked(&self, st: &mut State, m: pb::MoveAsk) -> Vec<String> {
        let now = std::time::Instant::now();
        st.moves.retain(|_, (_, _, t)| now.duration_since(*t) < MOVE_ASK_FOR);
        let name = if m.player_name.is_empty() { plugins::hex(&m.player_uuid)[..8].to_string() } else { m.player_name.clone() };
        let from = if m.from_home.is_empty() { "no home".to_string() } else { m.from_home.clone() };
        // The same ask can arrive by more than one path: say it once.
        let again = st.moves.get(&m.player_uuid).is_some_and(|(_, _, t)| now.duration_since(*t) < std::time::Duration::from_secs(10));
        st.moves.insert(m.player_uuid, (name.clone(), from.clone(), now));
        if again {
            return vec![];
        }
        tracing::info!(player = %name, from = %from, "a player asks to move home here");
        vec![format!("{name} asks to move their home here from {from}. A host accepts with /dirtblock accept {name} (or decline); the ask lasts 30 minutes.")]
    }

    fn find_move(st: &mut State, name: &str) -> Option<Vec<u8>> {
        let now = std::time::Instant::now();
        st.moves.retain(|_, (_, _, t)| now.duration_since(*t) < MOVE_ASK_FOR);
        st.moves.iter().find(|(_, (n, _, _))| n.eq_ignore_ascii_case(name)).map(|(u, _)| u.clone())
    }

    fn accept_move(&self, st: &mut State, r: &pb::PluginRequest) -> Vec<String> {
        if let Some(e) = self.host_check(st, "take players") {
            return vec![e];
        }
        let Some(uuid) = Self::find_move(st, &r.arg) else {
            return vec![format!("Nobody called {} is waiting to move here.", r.arg)];
        };
        let (name, from, _) = st.moves.remove(&uuid).unwrap();
        self.register(st, uuid, name.clone(), true);
        let line = format!("{name} moved their home from {from} to {}.", self.home_id);
        Self::notify(st, 0, vec![line.clone()]);
        vec![line]
    }

    fn decline_move(&self, st: &mut State, r: &pb::PluginRequest) -> Vec<String> {
        match Self::find_move(st, &r.arg) {
            Some(uuid) => {
                st.moves.remove(&uuid);
                vec![format!("Declined: {} stays with their current home.", r.arg)]
            }
            None => vec![format!("Nobody called {} is waiting to move here.", r.arg)],
        }
    }
}

// ---- World copies for joining homes (crate::snapshot) ----

/// A joining home waits this long after first asking before it gives up on a copy.
const SNAP_ASK_FOR: std::time::Duration = std::time::Duration::from_secs(3 * 60);

impl Hub {
    /// Ask the game server to save the world and zip it.
    fn start_snapshot(&self, st: &mut State) -> Vec<String> {
        if let Some((_, _, since)) = &st.snaps.making {
            if since.elapsed() < snapshot::MAKING_FOR {
                return vec!["A world copy is being made already.".into()];
            }
        }
        if st.game.is_none() || !st.game_ready {
            return vec!["The game server is not connected, so no world copy can be made now.".into()];
        }
        if st.snaps.joining.is_some() || st.snaps.install.is_some() {
            return vec!["This home is still joining: it cannot make a world copy until its own is in place.".into()];
        }
        st.snaps.making = Some((HashMap::new(), 0, std::time::Instant::now()));
        let env = Envelope { body: Some(Body::Notice(pb::PluginNotice { make_snapshot: true, ..Default::default() })) };
        Self::send_game(st, &env);
        vec!["Making a world copy for joining homes (the world saves; this can take a minute).".into()]
    }

    /// Start over from another home's world copy, as a joining home does (for a home whose world
    /// was made wrong). This home's own copies are of the old world: they are forgotten.
    fn rejoin(&self, st: &mut State) -> Vec<String> {
        if st.snaps.joining.is_some() || st.snaps.install.is_some() {
            return vec!["Already waiting for a world copy.".into()];
        }
        let linked: Vec<String> = self.links.lock().unwrap().mine.iter().cloned().collect();
        if linked.is_empty() {
            return vec!["No other home is linked now, so there is no one to take a world copy from.".into()];
        }
        if let Err(e) = st.snaps.forget_all() {
            return vec![format!("Forgetting this home's world copies failed: {e:#}")];
        }
        st.snaps.set_joining(Some(None));
        st.snap_asked = Some(std::time::Instant::now());
        tracing::warn!(from = %linked.join(", "), "rejoining: asking for another home's world copy");
        self.send_peers(None, Lane::Live, &Envelope { body: Some(Body::SnapshotAsk(pb::SnapshotAsk {})) });
        vec![format!("Asked {} for a world copy. Once it is here the game server restarts to put it in place.", linked.join(", "))]
    }

    /// Timer: make a copy when the newest is older than `max_age_ms`. Only hosts do.
    pub fn maybe_snapshot(&self, max_age_ms: i64) {
        let mut st = self.state.lock().unwrap();
        if !st.registry.is_host(self.key.public().as_bytes()) || st.snaps.making.is_some() || !st.game_ready {
            return;
        }
        // A home on its own has no one to join it yet; an invite makes a copy when needed.
        if st.registry.book.current_keys().len() < 2 {
            return;
        }
        if st.snaps.newest().is_some_and(|i| hlc::wall_ms() - i.made_at_ms < max_age_ms) {
            return;
        }
        let lines = self.start_snapshot(&mut st);
        for l in lines {
            tracing::info!("{l}");
        }
    }

    /// The game server wrote the zip: store it and the kept log, off the lock.
    fn snapshot_made(&self, st: &mut State, r: &pb::PluginRequest) -> Vec<String> {
        let Some((covers, made_at, _)) = st.snaps.making.clone().filter(|(_, t, _)| *t != 0) else {
            return vec!["A world copy arrived that was not asked for; ignoring it.".into()];
        };
        let all = match st.store.missing(&HashMap::new(), None, None) {
            Ok(a) => a,
            Err(e) => {
                st.snaps.making = None;
                return vec![format!("Making the world copy failed: reading the change log: {e:#}")];
            }
        };
        let kept = snapshot::kept_part(all, &covers);
        let hub = self.clone();
        let zip = std::path::PathBuf::from(&r.path);
        let version = r.version.clone();
        std::thread::spawn(move || {
            let made = (|| -> anyhow::Result<pb::SnapshotInfo> {
                let tmp = hub.data_dir.join("snapshot-kept.tmp");
                snapshot::write_log(&tmp, &kept)?;
                let (kh, kn) = hub.files.add(&tmp)?;
                let _ = std::fs::remove_file(&tmp);
                let (zh, zn) = hub.files.add(&zip)?;
                let _ = std::fs::remove_file(&zip);
                Ok(pb::SnapshotInfo {
                    zip_sha256: zh.to_vec(), zip_size: zn, kept_sha256: kh.to_vec(), kept_size: kn,
                    made_by: hub.home_id.clone(), made_at_ms: made_at, covers: covers.clone(), game_version: version,
                })
            })();
            let mut st = hub.state.lock().unwrap();
            st.snaps.making = None;
            let line = match made {
                Ok(info) => {
                    let line = format!("World copy made: {} MB, with {} kept changes. Joining homes start from it.", (info.zip_size + info.kept_size).div_ceil(1024 * 1024), kept.len());
                    match st.snaps.add(info, &hub.files) {
                        Ok(()) => line,
                        Err(e) => format!("Saving the world copy list failed: {e:#}"),
                    }
                }
                Err(e) => {
                    let _ = std::fs::remove_file(&zip);
                    format!("Making the world copy failed: {e:#}")
                }
            };
            Self::notify(&mut st, 0, vec![line]);
        });
        vec![]
    }

    /// Joining: give up on a copy and catch up from the change log the old way.
    fn snap_fallback(&self, st: &mut State, why: &str) {
        st.snaps.set_joining(None);
        st.snap_asked = None;
        Self::notify(st, 0, vec![format!("{why}: catching up on the shared world from the change log instead (slower for an old world).")]);
        let have = pb::Have { seen: st.store.have(), own_after: None, wall_ms: hlc::wall_ms(), report: false, build: st.up.running(), failed_build: st.up.failed, updating: Self::updating(&st) };
        self.send_peers(None, Lane::Reliable, &Envelope { body: Some(Body::Have(have)) });
    }

    /// Every few seconds while joining: give up on a silent wait, or put a fetched copy in place.
    fn watch_snapshot(&self, st: &mut State) {
        match st.snaps.joining.clone() {
            Some(None) => {
                if st.snap_asked.is_some_and(|t| t.elapsed() > SNAP_ASK_FOR) {
                    self.snap_fallback(st, "No host answered with a world copy");
                }
            }
            Some(Some(info)) => {
                let (Some(zh), Some(kh)) = (snapshot::hash_of(&info.zip_sha256), snapshot::hash_of(&info.kept_sha256)) else { return };
                if self.files.has(&zh) && self.files.has(&kh) {
                    if let Err(e) = self.install_snapshot(st, info) {
                        tracing::error!("putting the world copy in the log's place failed: {e:#}");
                        let _ = std::fs::remove_file(self.files.path(&kh));
                        let _ = std::fs::remove_file(self.files.path(&zh));
                        self.snap_fallback(st, &format!("The world copy could not be used ({e:#})"));
                    }
                }
            }
            None => {}
        }
    }

    /// Both files are here: add the kept changes, count the copy as held, and hand the world to
    /// the game server to put in place at its next start.
    fn install_snapshot(&self, st: &mut State, info: pb::SnapshotInfo) -> anyhow::Result<()> {
        let kh = snapshot::hash_of(&info.kept_sha256).unwrap();
        let kept = snapshot::read_log(&self.files.path(&kh))?;
        let mut added = 0;
        for c in kept {
            let Some(s) = c.stamp.clone() else { continue };
            if s.home_id == self.home_id || st.store.has(&s.home_id, c.home_seq) || st.store.has_stamp(&s) {
                continue;
            }
            // From another home: checked like any change that arrives.
            match &c.body {
                Some(change::Body::Proposal(p)) if st.registry.valid_proposal(p) => drop(st.registry.add_proposal(&s, p.clone())),
                Some(change::Body::Clash(p)) if plugins::valid_clash(p) => drop(st.registry.add_clash(&s, p.clone())),
                Some(change::Body::Vote(v)) if st.registry.valid_vote(v) => drop(st.registry.add_vote(&s, v.clone())),
                Some(change::Body::OpSeed(x)) if crate::ops::valid_seed(x) => drop(st.registry.add_op_seed(&s, x.clone())),
                Some(change::Body::Op(p)) if crate::ops::valid_proposal(p) => drop(st.registry.add_op(&s, p.clone())),
                Some(change::Body::WlSeed(x)) if crate::ops::valid_wl_seed(x) => drop(st.registry.add_wl_seed(&s, x.clone())),
                Some(change::Body::Wl(c)) if crate::ops::valid_wl(c) => drop(st.registry.add_wl(&s, c.clone())),
                Some(change::Body::SetSeed(x)) if crate::ops::valid_set_seed(x) => drop(st.registry.add_set_seed(&s, x.clone())),
                Some(change::Body::Set(c)) if crate::ops::valid_set(c) => drop(st.registry.add_set(&s, c.clone())),
                Some(change::Body::Hosts(l)) if hosts::valid_list(l) => drop(st.registry.add_host_list(&s, l.clone())),
                Some(change::Body::Invite(i)) if hosts::valid_invite(i) => drop(st.registry.add_invite(&s, i.clone())),
                Some(change::Body::Registration(r)) if land::valid_home(r) => drop(st.land.add_home(&s, r.clone())),
                Some(change::Body::Claim(cl)) if land::valid_claim(cl) => st.land.add_claim(&s, cl.clone()),
                Some(change::Body::Player(_)) => {}
                _ => continue, // a bad signature, or a kind the kept log never holds
            }
            st.hlc.observe(&s);
            st.store.append(&c)?;
            added += 1;
        }
        // Our own changes are not counted as held: this home's log has them, or never made them.
        let mut base = info.covers.clone();
        base.remove(&self.home_id);
        st.store.set_base(&base)?;
        st.snaps.set_joining(None);
        st.snap_asked = None;
        st.snaps.set_install(Some(info));
        tracing::info!(kept = added, "world copy added to the log; catching up from it");
        Self::notify(st, 0, vec!["World copy downloaded. The game server restarts now to put it in place.".into()]);
        self.send_install(st);
        self.send_homes(st);
        // Now catch up on everything since the copy.
        let have = pb::Have { seen: st.store.have(), own_after: None, wall_ms: hlc::wall_ms(), report: false, build: st.up.running(), failed_build: st.up.failed, updating: Self::updating(&st) };
        self.send_peers(None, Lane::Reliable, &Envelope { body: Some(Body::Have(have)) });
        Ok(())
    }

    /// Tell the game server to put the world copy in place (at its next start).
    fn send_install(&self, st: &mut State) {
        let Some(info) = st.snaps.install.clone() else { return };
        let Some(zh) = snapshot::hash_of(&info.zip_sha256) else { return };
        let path = self.files.path(&zh);
        // Not canonicalize: on Windows that gives a \\?\ path, which Java does not read.
        let path = std::path::absolute(&path).unwrap_or(path);
        let mut covers = info.covers.clone();
        covers.remove(&self.home_id);
        let env = Envelope { body: Some(Body::Notice(pb::PluginNotice { install_zip: path.display().to_string(), install_covers: covers, ..Default::default() })) };
        Self::send_game(st, &env);
    }
}

// ---- Dirtblock updating itself (crate::update) ----

impl Hub {
    fn updating(st: &State) -> bool {
        st.countdown.is_some() || st.up.trial.as_ref().is_some_and(|t| t.restart)
    }

    /// Wait for an update to carry out (main shuts the network down, then hands over).
    pub async fn wait_go(&self) -> Go {
        loop {
            if let Some(g) = self.go.lock().unwrap().take() {
                return g;
            }
            self.go_note.notified().await;
        }
    }

    fn start_go(&self, st: &mut State, g: Go) {
        st.going = true;
        *self.go.lock().unwrap() = Some(g);
        self.go_note.notify_one();
    }

    fn game_dir(st: &State) -> Option<std::path::PathBuf> {
        st.installer.game_dir().map(|p| p.to_path_buf())
    }

    fn release_hold(st: &State) {
        if let Some(g) = Self::game_dir(st) {
            let _ = std::fs::remove_file(g.join(update::HOLD_FILE));
        }
    }

    /// The game finished starting: an update on trial came up.
    fn update_ready(&self, st: &mut State, jar: &str) {
        if !jar.is_empty() {
            let jar = std::path::PathBuf::from(jar);
            if st.up.plugin_jar.as_ref() != Some(&jar) {
                st.up.plugin_jar = Some(jar);
                st.up.save(&self.data_dir);
            }
        }
        let Some(t) = st.up.trial.take() else { return };
        st.up.installed = st.up.installed.max(t.build);
        st.up.save(&self.data_dir);
        Self::release_hold(st);
        st.report_soon = true;
        tracing::info!(build = t.build, "updated: the server started with the new Dirtblock");
        Self::notify(st, 0, vec![format!("Dirtblock updated to build {}.", t.build)]);
    }

    /// The game's link closed.
    fn update_on_stop(&self, st: &mut State, clean: bool) {
        if st.going {
            return;
        }
        if st.up.trial.is_some() && !clean {
            self.start_go(st, Go::Rollback("the server stopped before it finished starting".into()));
            return;
        }
        let Some((b, _)) = st.countdown else { return };
        if !clean {
            // Crashed during the countdown: try again when it is back.
            st.countdown = None;
            Self::release_hold(st);
            return;
        }
        let Some(r) = st.release.clone().filter(|r| r.build == b) else { return };
        self.swap_now(st, r, true);
    }

    fn swap_now(&self, st: &mut State, r: pb::Release, restart: bool) {
        let program = st.staged.as_ref().filter(|s| s.0 == r.build).and_then(|s| s.1.clone());
        let jar = <plugins::Hash>::try_from(r.plugin_sha256.as_slice()).ok().map(|h| self.files.path(&h));
        let jar = jar.filter(|src| {
            let cur = st.up.plugin_jar.as_ref().and_then(|p| crate::files::hash_file(p).ok()).map(|x| x.0);
            let new = crate::files::hash_file(src).ok().map(|x| x.0);
            st.up.plugin_jar.is_some() && cur != new
        });
        tracing::info!(build = r.build, restart, "updating this home");
        self.start_go(st, Go::Swap { release: r, jar, program, restart });
    }

    /// Releases handed in by `dirtblock-sync release`.
    fn take_inbox(&self) {
        for (dir, r) in update::inbox(&self.data_dir) {
            let fail = |why: String| {
                tracing::error!(dir = %dir.display(), "release not taken: {why}");
                let _ = std::fs::rename(&dir, dir.with_extension("rejected"));
            };
            if !update::valid(&r, self.release_key.as_ref()) {
                fail("not signed with the release key this build trusts".into());
                continue;
            }
            let mut ok = true;
            for (name, want) in [("plugin.jar", &r.plugin_sha256), ("linux", &r.linux_sha256), ("windows", &r.windows_sha256)] {
                match self.files.add(&dir.join(name)) {
                    Ok((h, _)) if h[..] == want[..] => {}
                    Ok(_) => { fail(format!("{name} does not match the release")); ok = false; break; }
                    Err(e) => { fail(format!("{name}: {e:#}")); ok = false; break; }
                }
            }
            if !ok {
                continue;
            }
            {
                let mut st = self.state.lock().unwrap();
                if st.release.as_ref().is_none_or(|o| o.build < r.build) {
                    tracing::info!(build = r.build, "release taken in; it goes out to the other homes");
                    self.local_change(&mut st, change::Body::Release(r.clone()), vec![]);
                    st.release = Some(r);
                } else {
                    tracing::warn!(build = r.build, "release not taken: a newer or equal one is already out");
                }
            }
            if let Err(e) = std::fs::remove_dir_all(&dir) {
                tracing::warn!(dir = %dir.display(), "could not clear the inbox: {e}");
            }
        }
    }

    /// Whether every home ahead of this one in the host list that is linked now has finished this build.
    fn my_turn(&self, st: &mut State, build: u64) -> bool {
        let hosts = st.registry.book.current().hosts.clone();
        let me = self.key.public();
        let pos = hosts.iter().position(|h| h.public_key == me.as_bytes()).unwrap_or(hosts.len());
        let mut waiting = Vec::new();
        {
            let l = self.links.lock().unwrap();
            for h in &hosts[..pos] {
                let name = if h.home_id.is_empty() { st.peer_names.get(&h.public_key).cloned() } else { Some(h.home_id.clone()) };
                let Some(name) = name else { continue };
                if !l.mine.contains(&name) {
                    continue; // off or out of reach: it updates when it is back
                }
                match l.builds.get(&name) {
                    Some((b, failed, busy)) if *failed >= build || (*b >= build && !busy) => {}
                    _ => waiting.push(name),
                }
            }
        }
        if waiting.is_empty() {
            st.ring_wait = None;
            return true;
        }
        let since = match st.ring_wait {
            Some((b, t)) if b == build => t,
            _ => {
                tracing::info!(build, waiting = %waiting.join(", "), "update: waiting for the homes ahead of this one");
                let now = std::time::Instant::now();
                st.ring_wait = Some((build, now));
                now
            }
        };
        if since.elapsed() > update::RING_STALL {
            tracing::warn!(build, waiting = %waiting.join(", "), "update: the homes ahead have not finished in 30 minutes; going ahead");
            return true;
        }
        false
    }

    /// Every few seconds: take in new releases, watch an update on trial, and start this home's turn.
    fn watch_update(&self) {
        self.take_inbox();
        let report = std::mem::take(&mut self.state.lock().unwrap().report_soon);
        if report {
            self.report_have();
        }
        let mut st = self.state.lock().unwrap();
        if st.going {
            return;
        }
        if let Some(t) = st.up.trial.clone() {
            // A start that wrote the server log after the update, then went quiet without becoming ready.
            if st.game.is_none() {
                let log = Self::game_dir(&st).map(|g| g.join("logs").join("latest.log"));
                let modified = log.and_then(|l| std::fs::metadata(l).and_then(|m| m.modified()).ok());
                let modified_ms = modified.and_then(|m| m.duration_since(std::time::UNIX_EPOCH).ok()).map(|d| d.as_millis() as i64).unwrap_or(0);
                let quiet = hlc::wall_ms() - modified_ms;
                if modified_ms > t.at_ms && quiet > st.installer.startup_timeout.as_millis() as i64 {
                    self.start_go(&mut st, Go::Rollback("the server started but never became ready".into()));
                }
            }
            return;
        }
        let Some(r) = st.release.clone() else { return };
        if r.build <= st.up.running() || r.build <= st.up.attempted {
            return;
        }
        if !update::release_files(&r).iter().all(|(h, _)| self.files.has(h)) {
            return; // still fetching
        }
        if let Some((_, since)) = st.countdown {
            if since.elapsed() < std::time::Duration::from_secs(update::RESTART_IN_SECS as u64 + 300) {
                return;
            }
            tracing::warn!("update: the server did not restart after its countdown; asking again");
            st.countdown = None;
        }
        if !self.my_turn(&mut st, r.build) {
            return;
        }
        if st.up.plugin_jar.is_none() {
            // An older plugin does not say where its jar is: the usual place.
            if let Some(j) = Self::game_dir(&st).map(|g| g.join("plugins").join("dirtblock.jar")).filter(|j| j.is_file()) {
                st.up.plugin_jar = Some(j);
            }
        }
        if st.staged.as_ref().map(|s| s.0) != Some(r.build) {
            // Check the new program runs before anything stops.
            let src = update::own_program(&r).map(|h| self.files.path(&h));
            let current = std::env::current_exe().ok().and_then(|e| crate::files::hash_file(&e).ok()).map(|x| x.0);
            let src = src.filter(|p| crate::files::hash_file(p).ok().map(|x| x.0) != current);
            drop(st);
            let staged = match src {
                None => Ok(None),
                Some(p) => update::stage(&self.data_dir, &p, r.build).map(Some),
            };
            st = self.state.lock().unwrap();
            match staged {
                Ok(p) => st.staged = Some((r.build, p)),
                Err(e) => {
                    tracing::error!(build = r.build, "update: the new program failed its check here: {e:#}");
                    st.up.attempted = st.up.attempted.max(r.build);
                    st.up.failed = st.up.failed.max(r.build);
                    st.up.save(&self.data_dir);
                    st.report_soon = true;
                    Self::notify(&mut st, 0, vec![format!("Dirtblock build {} did not pass its check here and was skipped: {e:#}", r.build)]);
                    return;
                }
            }
        }
        if st.game.is_some() {
            if let Some(g) = Self::game_dir(&st) {
                let _ = std::fs::write(g.join(update::HOLD_FILE), b"");
            }
            st.countdown = Some((r.build, std::time::Instant::now()));
            st.report_soon = true;
            tracing::info!(build = r.build, "update: asking the server to restart");
            let n = pb::PluginNotice { restart_in_secs: update::RESTART_IN_SECS, ..Default::default() };
            Self::send_game(&mut st, &Envelope { body: Some(Body::Notice(n)) });
        } else {
            self.swap_now(&mut st, r, false);
        }
    }
}

/// A shared setting in words, for the op who changed it.
fn describe_setting(x: &pb::Setting) -> String {
    let (kind, rest) = x.key.split_once(':').unwrap_or((x.key.as_str(), ""));
    let name = x.value.split('\t').next().unwrap_or("");
    match (kind, x.value.is_empty()) {
        ("ban", true) => "pardoned a player".into(),
        ("ban", false) => format!("banned {name}"),
        ("banip", true) => format!("pardoned {rest}"),
        ("banip", false) => format!("banned {rest}"),
        ("gamerule", _) => format!("{} = {}", rest.rsplit(':').next().unwrap_or(rest), x.value),
        ("border", _) => format!("world border of {rest}: {}", x.value),
        ("spawn", _) => format!("world spawn of {rest}: {}", x.value),
        _ => format!("{} = {}", x.key, x.value),
    }
}

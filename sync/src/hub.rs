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
use crate::store::Store;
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
}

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
    theirs: HashMap<String, std::collections::HashSet<String>>,
}

pub fn is_live(env: &Envelope) -> bool {
    matches!(
        env.body,
        Some(Body::Pose(_)) | Some(Body::Action(_)) | Some(Body::Presence(_)) | Some(Body::Check(_)) | Some(Body::Sections(_))
            | Some(Body::Mobs(_)) | Some(Body::Hit(_))
    )
}

impl Hub {
    #[allow(clippy::too_many_arguments)]
    pub fn new(home_id: String, mut store: Store, key: SecretKey, book: HostBook, files: Arc<Files>, installer: Installer, data_dir: std::path::PathBuf, announce: Vec<String>) -> Self {
        let (to_peers, _) = broadcast::channel(4096);
        let mut hlc = Hlc::new(home_id.clone());
        if let Some(latest) = store.latest() {
            hlc.observe(latest); // never stamp behind what is already in the log
        }
        let next_seq = store.max_seq(&home_id) + 1;
        // Proposals and votes: replayed from the log, so every home works them out the same way.
        let mut registry = Registry::new(book);
        let version = registry.host_list_version();
        match store.missing(&HashMap::new(), None, None) {
            Ok(all) => {
                for c in all {
                    let Some(s) = c.stamp.clone() else { continue };
                    match c.body {
                        Some(change::Body::Proposal(p)) => drop(registry.add_proposal(&s, p)),
                        Some(change::Body::Vote(v)) => drop(registry.add_vote(&s, v)),
                        Some(change::Body::Hosts(l)) => drop(registry.add_host_list(&s, l)),
                        Some(change::Body::Invite(i)) => drop(registry.add_invite(&s, i)),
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
        st.game_clean = false;
        st.game = Some(tx);
        let waiting = std::mem::take(&mut st.notices);
        if !waiting.is_empty() {
            Self::notify(&mut st, 0, waiting);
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
            let ids: Vec<_> = st.presence.iter().filter(|(_, (_, l))| *l).map(|(k, _)| k.clone()).collect();
            ids.into_iter().filter_map(|k| st.presence.remove(&k)).map(|(p, _)| p).collect()
        };
        for mut p in gone {
            p.online = false;
            self.send_peers(None, Lane::Live, &Envelope { body: Some(Body::Presence(p)) });
        }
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
                    // Under the lock, so a peer's catch-up and this broadcast cannot cross.
                    self.send_peers(None, lane, &env);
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
        let mut st = self.state.lock().unwrap();
        match &env.body {
            Some(Body::Change(c)) => {
                let Some(stamp) = &c.stamp else { return };
                if stamp.home_id == self.home_id || st.store.has(&stamp.home_id, c.home_seq) {
                    return; // our own change coming back, or a repeat
                }
                // Proposals and votes must carry a host's signature, or they are not kept or passed on.
                let event = match &c.body {
                    Some(change::Body::Proposal(p)) => {
                        if !st.registry.valid_proposal(p) {
                            tracing::warn!(home = %peer_home, "dropped a plugin proposal with a bad signature");
                            return;
                        }
                        st.registry.add_proposal(stamp, p.clone())
                    }
                    Some(change::Body::Vote(v)) => {
                        if !st.registry.valid_vote(v) {
                            tracing::warn!(home = %peer_home, "dropped a vote with a bad signature");
                            return;
                        }
                        st.registry.add_vote(stamp, v.clone())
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
            }
            Some(Body::Have(h)) => {
                let (n, bytes) = Self::catch_up(&mut st, &h.seen, None, None);
                tracing::info!(home = %peer_home, changes = n, "catching up a home");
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
            | Some(Body::Mobs(_)) | Some(Body::Hit(_)) => {
                Self::send_game(&mut st, &env)
            }
            Some(Body::Goodbye(_)) => {
                drop(st);
                self.peer_gone(peer_home);
            }
            Some(Body::Links(l)) => {
                drop(st);
                self.links.lock().unwrap().theirs.insert(peer_home.to_string(), l.homes.iter().cloned().collect());
            }
            _ => {}
        }
    }

    /// What this home holds, to send a peer right after Hello.
    pub fn have(&self) -> pb::Have {
        pb::Have { seen: self.state.lock().unwrap().store.have(), own_after: None }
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
        }
        if self.links.lock().unwrap().mine.insert(peer_home.to_string()) {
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
    pub fn peer_gone(&self, peer_home: &str) {
        let changed = {
            let mut l = self.links.lock().unwrap();
            l.theirs.remove(peer_home);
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
        let env = Envelope { body: Some(Body::Notice(pb::PluginNotice { request_id, lines })) };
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
        st.registry.wanted_files().into_iter().filter(|(h, _)| !self.files.has(h)).collect()
    }

    pub fn shareable(&self, h: &plugins::Hash) -> bool {
        self.state.lock().unwrap().registry.shareable(h)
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
    }

    fn request(&self, st: &mut State, r: pb::PluginRequest) {
        let id = r.request_id;
        let lines = match r.kind.as_str() {
            "ready" => {
                st.installer.ready();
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
            "propose" => self.propose(st, &r),
            "vote" => self.vote(st, &r),
            "invite" => self.invite(st, &r),
            "join" => self.join(st, &r),
            "unhost" => self.unhost(st, &r),
            "hosts" => self.hosts_list(st),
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
        vec![
            format!("Invite made for 24 hours, for one home. On the new home's server console, run:"),
            format!("Join code: /dirtblock join {code}"),
            "The new home must use the same world seed. Then the hosts vote; it starts sharing once more than half say yes.".into(),
        ]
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
        if id.is_empty() || id.len() > 32 {
            return Err("the joining home needs a home_id of up to 32 characters".into());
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
                    Some(change::Body::Vote(v)) => drop(reg.add_vote(&s, v)),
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
        Self::notify(&mut st, 0, vec![format!("This home has joined. Hosts: {}. Catching up on the shared world now.", Self::host_names(&cur))]);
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
}

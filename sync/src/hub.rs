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
use crate::plugins::{self, Event, Registry, Status};
use crate::store::Store;
use crate::pb::{self, change, envelope::Body, Envelope, Stamp};
use iroh::{EndpointId, PublicKey, SecretKey};
use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use tokio::sync::{broadcast, mpsc};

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
    pub fn new(home_id: String, mut store: Store, key: SecretKey, hosts: Vec<PublicKey>, files: Arc<Files>, installer: Installer) -> Self {
        let (to_peers, _) = broadcast::channel(4096);
        let mut hlc = Hlc::new(home_id.clone());
        if let Some(latest) = store.latest() {
            hlc.observe(latest); // never stamp behind what is already in the log
        }
        let next_seq = store.max_seq(&home_id) + 1;
        // Proposals and votes: replayed from the log, so every home works them out the same way.
        let mut registry = Registry::new(hosts);
        match store.missing(&HashMap::new(), None, None) {
            Ok(all) => {
                for c in all {
                    let Some(s) = c.stamp.clone() else { continue };
                    match c.body {
                        Some(change::Body::Proposal(p)) => drop(registry.add_proposal(&s, p)),
                        Some(change::Body::Vote(v)) => drop(registry.add_vote(&s, v)),
                        _ => {}
                    }
                }
            }
            Err(e) => tracing::error!("reading the change log for plugin votes failed: {e:#}"),
        }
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
        }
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
        let hello = pb::Hello { home_id: self.home_id.clone(), protocol: crate::peers::PROTOCOL };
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
                    _ => None,
                };
                if let Some(e) = event {
                    let lines = Self::describe(&st, &e);
                    Self::notify(&mut st, 0, lines);
                }
                let skew = st.hlc.observe(stamp);
                if skew > hlc::SKEW_WARN_MS {
                    tracing::warn!(home = %stamp.home_id, skew_ms = skew, "a home's clock is ahead of ours");
                }
                if let Err(e) = st.store.append(c) {
                    tracing::error!("saving a change failed: {e:#}");
                }
                Self::send_game(&mut st, &env);
                self.send_peers(Some(peer), Lane::Reliable, &env);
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
    pub fn linked(&self, peer_home: &str) {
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
                Self::notify(st, 0, open);
                return;
            }
            "propose" => self.propose(st, &r),
            "vote" => self.vote(st, &r),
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
            host_list_version: st.registry.host_list_version,
            home_id: self.home_id.clone(),
            approve: true,
            player_uuid: r.player_uuid.clone(),
            player_name: r.player_name.clone(),
            ..Default::default()
        };
        plugins::sign_vote(&self.key, &mut v);
        let vs = self.local_change(st, change::Body::Vote(v.clone()), r.player_uuid.clone());
        let ev = st.registry.add_vote(&vs, v);
        let short = plugins::short(&subject);
        let mut out = vec![format!(
            "Proposed {} as {short}. It needs a yes from {} of {} homes, cast by at least {} different opped players, within 7 days.",
            Self::title(&p), st.registry.majority(), st.registry.host_count(), plugins::MIN_PLAYERS
        )];
        out.push(format!("Your home voted yes. Others vote with /dirtblock vote {short} yes|no"));
        if matches!(ev, Some(Event::Approved(_))) {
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
        let id = match st.registry.find(&r.arg) {
            Ok(h) => h,
            Err(e) => return vec![e],
        };
        let e = &st.registry.entries[&id];
        match &e.status {
            Status::Approved(_) => return vec!["That proposal is approved already; a change needs a new proposal.".into()],
            Status::Expired => return vec!["That proposal has expired; propose it again.".into()],
            _ => {}
        }
        let mut v = pb::Vote {
            subject_sha256: id.to_vec(),
            host_list_version: st.registry.host_list_version,
            home_id: self.home_id.clone(),
            approve: r.flag,
            player_uuid: r.player_uuid.clone(),
            player_name: r.player_name.clone(),
            ..Default::default()
        };
        plugins::sign_vote(&self.key, &mut v);
        let stamp = self.local_change(st, change::Body::Vote(v.clone()), r.player_uuid.clone());
        let ev = st.registry.add_vote(&stamp, v);
        let mut out = vec![format!(
            "This home votes {} on {} ({}) for {}. {}",
            if r.flag { "yes" } else { "no" }, plugins::short(&id), Self::title(&st.registry.entries[&id].proposal),
            r.player_name, Self::tally(st, &id)
        )];
        if let Some(ev @ Event::Approved(_)) = ev {
            let lines = Self::describe(st, &ev);
            Self::notify(st, 0, lines.clone());
            out.extend(lines);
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
}

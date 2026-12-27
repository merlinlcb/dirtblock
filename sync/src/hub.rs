//! The hub joins the game link and the peer links.
//!
//! Reliable frames (changes) are stamped, saved to the change log, and passed along to every peer
//! except the one they came from. Live frames go to direct peers only and are never saved.
//!
//! Catch-up: whoever connects (a peer, or the game server) first says what it has with `Have`.
//! Until then it is sent no changes; the answer is everything it lacks from the log, oldest
//! first, and after that it gets new changes as they come. Saving and sending happen under one
//! lock, so a change is either in the catch-up or arrives after it, never lost between.

use crate::frame;
use crate::hlc::{self, Hlc};
use crate::store::Store;
use crate::pb::{self, envelope::Body, Envelope};
use iroh::EndpointId;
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
}

#[derive(Clone)]
pub struct Hub {
    home_id: String,
    state: Arc<Mutex<State>>,
    to_peers: broadcast::Sender<Outbound>,
}

pub fn is_live(env: &Envelope) -> bool {
    matches!(
        env.body,
        Some(Body::Pose(_)) | Some(Body::Action(_)) | Some(Body::Presence(_)) | Some(Body::Check(_)) | Some(Body::Sections(_))
    )
}

impl Hub {
    pub fn new(home_id: String, store: Store) -> Self {
        let (to_peers, _) = broadcast::channel(4096);
        let mut hlc = Hlc::new(home_id.clone());
        if let Some(latest) = store.latest() {
            hlc.observe(latest); // never stamp behind what is already in the log
        }
        let next_seq = store.max_seq(&home_id) + 1;
        Self {
            state: Arc::new(Mutex::new(State {
                hlc,
                next_seq,
                store,
                presence: HashMap::new(),
                game: None,
                game_ready: false,
            })),
            home_id,
            to_peers,
        }
    }

    pub fn home_id(&self) -> &str {
        &self.home_id
    }

    pub fn subscribe(&self) -> broadcast::Receiver<Outbound> {
        self.to_peers.subscribe()
    }

    fn send_peers(&self, from: Option<EndpointId>, lane: Lane, env: &Envelope) {
        let _ = self.to_peers.send(Outbound { from, to: None, lane, bytes: Arc::new(frame::encode(env)) });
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

    /// Every change the holder of `have` lacks, as one run of frames.
    fn catch_up(st: &mut State, have: &HashMap<String, u64>, skip_home: Option<&str>) -> (usize, Vec<u8>) {
        let changes = match st.store.missing(have, skip_home) {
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
        st.game = Some(tx);
    }

    pub fn detach_game(&self) {
        let gone: Vec<pb::PlayerPresence> = {
            let mut st = self.state.lock().unwrap();
            st.game = None;
            st.game_ready = false;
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
                    c.home_seq = st.next_seq;
                    st.next_seq += 1;
                    if let Err(e) = st.store.append(c) {
                        tracing::error!("saving a change failed: {e:#}");
                    }
                    // Under the lock, so a peer's catch-up and this broadcast cannot cross.
                    self.send_peers(None, lane, &env);
                    return;
                }
                Some(Body::Have(h)) => {
                    // The game server's own changes come from it, so it never needs them back.
                    let (n, bytes) = Self::catch_up(&mut st, &h.seen, Some(&self.home_id));
                    tracing::info!(changes = n, "catching up the game server");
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
                Some(Body::Hello(_)) | Some(Body::Goodbye(_)) | None => return,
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
                let (n, bytes) = Self::catch_up(&mut st, &h.seen, None);
                tracing::info!(home = %peer_home, changes = n, "catching up a home");
                // Sent even when empty: it tells the link the peer is caught up.
                let _ = self.to_peers.send(Outbound { from: None, to: Some(peer), lane: Lane::Reliable, bytes: Arc::new(bytes) });
            }
            Some(Body::Presence(p)) => {
                if p.online {
                    st.presence.insert(p.player_id.clone(), (p.clone(), false));
                } else {
                    st.presence.remove(&p.player_id);
                }
                Self::send_game(&mut st, &env);
            }
            Some(Body::Pose(_)) | Some(Body::Action(_)) | Some(Body::Check(_)) | Some(Body::Sections(_)) => {
                Self::send_game(&mut st, &env)
            }
            Some(Body::Goodbye(_)) => {
                drop(st);
                self.peer_gone(peer_home);
            }
            _ => {}
        }
    }

    /// What this home holds, to send a peer right after Hello.
    pub fn have(&self) -> pb::Have {
        pb::Have { seen: self.state.lock().unwrap().store.have() }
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

    /// A peer left or dropped: its players disappear here.
    pub fn peer_gone(&self, peer_home: &str) {
        let mut st = self.state.lock().unwrap();
        st.presence.retain(|_, (p, local)| *local || p.home_id != peer_home);
        let env = Envelope { body: Some(Body::Goodbye(pb::Goodbye { home_id: peer_home.to_string() })) };
        Self::send_game(&mut st, &env);
    }

    pub fn say_goodbye(&self) {
        let env = Envelope { body: Some(Body::Goodbye(pb::Goodbye { home_id: self.home_id.clone() })) };
        self.send_peers(None, Lane::Reliable, &env);
    }
}

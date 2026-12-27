//! The hub joins the game link and the peer links.
//!
//! Reliable frames (changes) are stamped, de-duplicated and passed along to every peer except the
//! one they came from. Live frames go to direct peers only. Stage 1 keeps the dedupe set in memory;
//! stage 2 replaces it with the persistent log and `Have` catch-up.

use crate::frame;
use crate::hlc::{self, Hlc};
use crate::pb::{self, envelope::Body, Envelope};
use iroh::EndpointId;
use std::collections::{HashMap, HashSet};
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
    pub from: Option<EndpointId>,
    pub lane: Lane,
    pub bytes: Arc<Vec<u8>>,
}

struct State {
    hlc: Hlc,
    next_seq: u64,
    seen: HashSet<(String, u64)>,
    /// Online players by id: (presence frame, true if they are at this home).
    presence: HashMap<Vec<u8>, (pb::PlayerPresence, bool)>,
    game: Option<mpsc::UnboundedSender<Arc<Vec<u8>>>>,
    /// Changes that arrived while the game server was not connected.
    pending_for_game: Vec<Arc<Vec<u8>>>,
}

#[derive(Clone)]
pub struct Hub {
    home_id: String,
    state: Arc<Mutex<State>>,
    to_peers: broadcast::Sender<Outbound>,
}

pub fn is_live(env: &Envelope) -> bool {
    matches!(env.body, Some(Body::Pose(_)) | Some(Body::Action(_)) | Some(Body::Presence(_)))
}

impl Hub {
    pub fn new(home_id: String) -> Self {
        let (to_peers, _) = broadcast::channel(4096);
        Self {
            state: Arc::new(Mutex::new(State {
                hlc: Hlc::new(home_id.clone()),
                next_seq: 1,
                seen: HashSet::new(),
                presence: HashMap::new(),
                game: None,
                pending_for_game: Vec::new(),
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
        let _ = self.to_peers.send(Outbound { from, lane, bytes: Arc::new(frame::encode(env)) });
    }

    fn send_game(st: &mut State, env: &Envelope, keep_if_offline: bool) {
        let bytes = Arc::new(frame::encode(env));
        match &st.game {
            Some(tx) if tx.send(bytes.clone()).is_ok() => {}
            _ => {
                st.game = None;
                if keep_if_offline {
                    st.pending_for_game.push(bytes);
                }
            }
        }
    }

    /// The game server connected: hand it everything it missed and who is online elsewhere.
    pub fn attach_game(&self, tx: mpsc::UnboundedSender<Arc<Vec<u8>>>) {
        let mut st = self.state.lock().unwrap();
        for bytes in st.pending_for_game.drain(..) {
            let _ = tx.send(bytes);
        }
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
                    c.stamp = Some(st.hlc.now());
                    c.home_seq = st.next_seq;
                    st.next_seq += 1;
                    let key = (self.home_id.clone(), c.home_seq);
                    st.seen.insert(key);
                }
                Some(Body::Presence(p)) => {
                    p.home_id = self.home_id.clone();
                    if p.online {
                        st.presence.insert(p.player_id.clone(), (p.clone(), true));
                    } else {
                        st.presence.remove(&p.player_id);
                    }
                }
                Some(Body::Hello(_)) | Some(Body::Goodbye(_)) | Some(Body::Have(_)) | None => return,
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
                let key = (stamp.home_id.clone(), c.home_seq);
                if stamp.home_id == self.home_id || !st.seen.insert(key) {
                    return; // our own change coming back, or a repeat
                }
                let skew = st.hlc.observe(stamp);
                if skew > hlc::SKEW_WARN_MS {
                    tracing::warn!(home = %stamp.home_id, skew_ms = skew, "a home's clock is ahead of ours");
                }
                Self::send_game(&mut st, &env, true);
                drop(st);
                self.send_peers(Some(peer), Lane::Reliable, &env);
            }
            Some(Body::Presence(p)) => {
                if p.online {
                    st.presence.insert(p.player_id.clone(), (p.clone(), false));
                } else {
                    st.presence.remove(&p.player_id);
                }
                Self::send_game(&mut st, &env, false);
            }
            Some(Body::Pose(_)) | Some(Body::Action(_)) => Self::send_game(&mut st, &env, false),
            Some(Body::Goodbye(_)) => {
                drop(st);
                self.peer_gone(peer_home);
            }
            _ => {}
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

    /// A peer left or dropped: its players disappear here.
    pub fn peer_gone(&self, peer_home: &str) {
        let mut st = self.state.lock().unwrap();
        st.presence.retain(|_, (p, local)| *local || p.home_id != peer_home);
        let env = Envelope { body: Some(Body::Goodbye(pb::Goodbye { home_id: peer_home.to_string() })) };
        Self::send_game(&mut st, &env, false);
    }

    pub fn say_goodbye(&self) {
        let env = Envelope { body: Some(Body::Goodbye(pb::Goodbye { home_id: self.home_id.clone() })) };
        self.send_peers(None, Lane::Reliable, &env);
    }
}

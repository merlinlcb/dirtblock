use anyhow::{Context, Result};
use iroh::SecretKey;
use serde::Deserialize;
use std::path::{Path, PathBuf};

#[derive(Debug, Clone, Deserialize)]
pub struct Config {
    /// Short human name for this home, e.g. "idaho". Must be unique in the group.
    pub home_id: String,
    /// Where the secret key and the change log live.
    #[serde(default = "default_data_dir")]
    pub data_dir: PathBuf,
    /// Local port the Paper plugin connects to (127.0.0.1 only).
    #[serde(default = "default_port")]
    pub local_port: u16,
    /// Public keys of the other homes at the start: the first host list. Once the home has a saved
    /// host list (`hosts.pb` in data_dir) this is ignored; the list then changes by invites and votes.
    #[serde(default)]
    pub peers: Vec<String>,
    /// Where other homes can reach this one ("ip:port", the iroh UDP port), put in invite codes
    /// and the host list. Optional with relays on; needed for tests without them.
    #[serde(default)]
    pub announce: Vec<String>,
    /// Use iroh's public relays and address lookup. Off = direct addresses only (tests on one LAN).
    #[serde(default = "yes")]
    pub use_relays: bool,
    /// Optional direct addresses per peer ("<key>@<ip:port>"), for tests without relays.
    #[serde(default)]
    pub direct: Vec<String>,
    /// UDP port for iroh; 0 = any.
    #[serde(default)]
    pub iroh_port: u16,
    /// The game server's folder (holding `plugins/`). Set it to install approved plugins there.
    #[serde(default)]
    pub game_dir: Option<PathBuf>,
    /// Approved plugins this host does not want on its own machine, by name.
    #[serde(default)]
    pub skip_plugins: Vec<String>,
    /// A start that writes nothing to the server log for this long without finishing has failed.
    #[serde(default = "default_startup_timeout")]
    pub startup_timeout_secs: u64,
    /// With no other host heard from for this long, check this home's own internet; if it is down,
    /// freeze the world until contact is back (maintenance mode).
    #[serde(default = "default_pause_after")]
    pub pause_after_secs: u64,
    /// Well-known addresses ("ip:port", TCP) for the internet check. Any one answering = working.
    #[serde(default = "default_internet_check")]
    pub internet_check: Vec<String>,
    /// How often to tell the other homes what this one holds, so each knows what it may trim.
    #[serde(default = "default_have_report")]
    pub have_report_secs: u64,
    /// How often to trim the change log of changes later ones replaced (0: only on request).
    #[serde(default = "default_compact_every")]
    pub compact_every_hours: u64,
    /// How old a host's newest world copy for joining homes may get before it makes another (0: only on request or invite).
    #[serde(default = "default_snapshot_every")]
    pub snapshot_every_hours: u64,
    /// The key Dirtblock releases must be signed with, if not the one built in (for your own builds).
    #[serde(default)]
    pub release_key: Option<String>,
    /// Test only: accept `netcut` requests, which drop and refuse every link to other homes.
    #[serde(default)]
    pub test_hooks: bool,
    /// Test only (needs test_hooks): run as if this home's clock were off by this many ms.
    #[serde(default)]
    pub clock_offset_ms: i64,
}

fn default_have_report() -> u64 {
    300
}

fn default_snapshot_every() -> u64 {
    168
}

fn default_compact_every() -> u64 {
    24
}

fn default_pause_after() -> u64 {
    20
}

fn default_internet_check() -> Vec<String> {
    // Public DNS first; then big web hosts (GitHub, Apple, Microsoft), because many home networks
    // block encrypted DNS and so refuse the first ones even with the internet working.
    ["1.1.1.1:443", "8.8.8.8:443", "9.9.9.9:443", "208.67.222.222:443", "140.82.112.3:443", "17.253.144.10:443", "13.107.42.14:443"]
        .map(String::from)
        .to_vec()
}

fn default_startup_timeout() -> u64 {
    300
}

fn default_data_dir() -> PathBuf {
    PathBuf::from("dirtblock-data")
}
fn default_port() -> u16 {
    25580
}
fn yes() -> bool {
    true
}

impl Config {
    pub fn load(path: &Path) -> Result<Self> {
        let text = std::fs::read_to_string(path)?;
        let cfg: Config = toml::from_str(&text)?;
        check_home_id(&cfg.home_id)?;
        Ok(cfg)
    }
}

/// A home's name is shown to players ("alice @ name") and is part of every change it makes, so it
/// cannot change later. Letters, digits, - and _ only: other marks separate fields in the logs.
pub fn check_home_id(id: &str) -> Result<()> {
    anyhow::ensure!(!id.is_empty(), "home_id must be set");
    anyhow::ensure!(id.chars().count() <= 20, "home_id {id:?} is too long (20 letters at most)");
    anyhow::ensure!(
        id.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_'),
        "home_id {id:?} may hold only letters, digits, - and _ (no spaces)"
    );
    Ok(())
}

#[cfg(test)]
mod home_id_tests {
    #[test]
    fn names() {
        for ok in ["idaho", "Merlins-House", "home_2"] {
            assert!(super::check_home_id(ok).is_ok(), "{ok}");
        }
        for bad in ["", "two words", "a,b", "a=b", "x@y", "this-name-is-far-too-long"] {
            assert!(super::check_home_id(bad).is_err(), "{bad}");
        }
    }
}

/// The home's permanent identity. Created once; its public half is the home's address.
pub fn load_or_create_key(dir: &Path) -> Result<SecretKey> {
    std::fs::create_dir_all(dir)?;
    let path = dir.join("secret.key");
    if let Ok(bytes) = std::fs::read(&path) {
        let arr: [u8; 32] = bytes
            .as_slice()
            .try_into()
            .context("secret.key must be 32 bytes")?;
        return Ok(SecretKey::from_bytes(&arr));
    }
    let key = SecretKey::generate();
    std::fs::write(&path, key.to_bytes())?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600))?;
    }
    Ok(key)
}

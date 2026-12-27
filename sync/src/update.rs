//! Dirtblock updating itself, home by home.
//!
//! - A release is the plugin jar plus the sync program for Linux and Windows, by SHA-256, signed
//!   with the release key. Only a release signed by the key this build trusts (`RELEASE_KEY`, or
//!   `release_key` in the config) is kept or passed on. `dirtblock-sync release` makes one and puts
//!   it in the running service's `release-inbox`; it then goes out like any change, and its files
//!   are fetched like plugin files, so a home that was away gets it when it is back.
//! - Homes take turns in host-list order: a home updates once every home ahead of it that is
//!   linked now runs the release (or has given up on it). A home that is off is not waited for.
//! - Its turn: with nobody on, the game restarts at once; else players are warned and it restarts
//!   after 5 minutes. After a clean stop the sync service puts the new jar in place, puts the new
//!   program in its own place (keeping the old one), and starts it. The start script, which waits
//!   while `dirtblock-updating` exists, starts the game again when `dirtblock-restart` appears.
//! - The new program must come up within a minute and the game must become ready, or both files
//!   go back to the old ones, the release is marked failed here, and the old program starts.

use crate::files::hash_file;
use crate::pb;
use anyhow::{bail, Context, Result};
use iroh::{PublicKey, SecretKey};
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

/// The public half of the release key. Its secret half stays on the machine that makes releases.
pub const RELEASE_KEY: &str = "eb22cb002e649fd108e17be64d5998320e759486eebdb8092d4e0ffbbc19f960";

const BUILD_NUM: &str = env!("DIRTBLOCK_BUILD_NUM");
/// Kept in the program so `release` can read the build from a file it cannot run.
static TAG: &str = concat!("<<dirtblock-build:", env!("DIRTBLOCK_BUILD_NUM"), ">>");

/// How long the next home waits for one ahead of it that is linked but has not updated yet.
pub const RING_STALL: Duration = Duration::from_secs(30 * 60);
/// How long a restart for an update waits for players to finish up.
pub const RESTART_IN_SECS: u32 = 300;
/// How long the new program has to come up.
const UP_WITHIN: Duration = Duration::from_secs(60);

/// Files in the game folder that the start scripts look at.
pub const HOLD_FILE: &str = "dirtblock-updating";
pub const RESTART_FILE: &str = "dirtblock-restart";

pub fn build() -> u64 {
    std::hint::black_box(TAG);
    BUILD_NUM.parse().unwrap_or(0)
}

/// The build number written inside a sync program, read without running it.
pub fn build_in(path: &Path) -> Result<u64> {
    let bytes = std::fs::read(path).with_context(|| format!("reading {}", path.display()))?;
    let needle = format!("<<dirtblock-{}:", "build"); // made at run time, so it is not itself a tag
    let n = needle.as_bytes();
    let mut i = 0;
    while let Some(off) = bytes[i..].windows(n.len()).position(|w| w == n) {
        let start = i + off + n.len();
        let digits: Vec<u8> = bytes[start..].iter().take(20).take_while(|b| b.is_ascii_digit()).copied().collect();
        if !digits.is_empty() && bytes[start + digits.len()..].starts_with(b">>") {
            return Ok(std::str::from_utf8(&digits)?.parse()?);
        }
        i = start;
    }
    bail!("{} is not a Dirtblock sync program", path.display())
}

fn msg(r: &pb::Release) -> Vec<u8> {
    let mut m = b"dirtblock-release/1".to_vec();
    m.extend_from_slice(&r.build.to_be_bytes());
    for (h, n) in [(&r.plugin_sha256, r.plugin_size), (&r.linux_sha256, r.linux_size), (&r.windows_sha256, r.windows_size)] {
        m.extend_from_slice(&(h.len() as u32).to_be_bytes());
        m.extend_from_slice(h);
        m.extend_from_slice(&n.to_be_bytes());
    }
    m.extend_from_slice(&r.made_at_ms.to_be_bytes());
    m.extend_from_slice(r.notes.as_bytes());
    m
}

pub fn sign(key: &SecretKey, r: &mut pb::Release) {
    r.signature = key.sign(&msg(r)).to_bytes().to_vec();
}

/// The key releases must be signed with: the config's `release_key` if set, else `RELEASE_KEY`.
pub fn trusted_key(config_key: Option<&str>) -> Option<PublicKey> {
    config_key.unwrap_or(RELEASE_KEY).trim().parse().ok()
}

pub fn valid(r: &pb::Release, key: Option<&PublicKey>) -> bool {
    let Some(k) = key else { return false };
    r.build > 0 && r.plugin_sha256.len() == 32 && crate::hosts::check(k.as_bytes(), &r.signature, &msg(r))
}

/// The files a release names: (hash, size), plugin first.
pub fn release_files(r: &pb::Release) -> Vec<(crate::plugins::Hash, u64)> {
    [(&r.plugin_sha256, r.plugin_size), (&r.linux_sha256, r.linux_size), (&r.windows_sha256, r.windows_size)]
        .into_iter()
        .filter_map(|(h, n)| Some((<crate::plugins::Hash>::try_from(h.as_slice()).ok()?, n)))
        .collect()
}

/// This machine's sync program in a release, if there is one for it.
pub fn own_program(r: &pb::Release) -> Option<crate::plugins::Hash> {
    let h = if cfg!(windows) { &r.windows_sha256 } else if cfg!(target_os = "linux") { &r.linux_sha256 } else { return None };
    <crate::plugins::Hash>::try_from(h.as_slice()).ok()
}

// ---- Making releases (on the machine that holds the release key) ----

pub fn key_path() -> PathBuf {
    if let Some(p) = std::env::var_os("DIRTBLOCK_RELEASE_KEY") {
        return PathBuf::from(p);
    }
    let base = std::env::var_os("XDG_CONFIG_HOME")
        .map(PathBuf::from)
        .or_else(|| std::env::var_os("APPDATA").map(PathBuf::from))
        .or_else(|| std::env::var_os("HOME").map(|h| PathBuf::from(h).join(".config")))
        .unwrap_or_else(|| PathBuf::from("."));
    base.join("dirtblock").join("release.key")
}

fn load_key(path: &Path) -> Result<SecretKey> {
    let bytes = std::fs::read(path).with_context(|| format!("reading the release key {}", path.display()))?;
    let arr: [u8; 32] = bytes.as_slice().try_into().context("the release key must be 32 bytes")?;
    Ok(SecretKey::from_bytes(&arr))
}

/// Make the release key if there is none yet (never replaces one), and return its public half.
pub fn make_key() -> Result<PublicKey> {
    let path = key_path();
    if path.exists() {
        return Ok(load_key(&path)?.public());
    }
    if let Some(d) = path.parent() {
        std::fs::create_dir_all(d)?;
    }
    let key = SecretKey::generate();
    std::fs::write(&path, key.to_bytes())?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600))?;
    }
    eprintln!("made the release key {}", path.display());
    Ok(key.public())
}

/// Sign a release and hand it to the service whose data folder this is (it picks it up within a few seconds).
pub fn make_release(data_dir: &Path, config_key: Option<&str>, jar: &Path, linux: &Path, windows: &Path, notes: &str) -> Result<u64> {
    let key = load_key(&key_path())?;
    if trusted_key(config_key).as_ref() != Some(&key.public()) {
        bail!("the release key {} is not the one this build trusts ({})", key.public(), config_key.unwrap_or(RELEASE_KEY));
    }
    let build = build_in(linux)?;
    let wb = build_in(windows)?;
    anyhow::ensure!(build > 0, "{} is build 0: make releases with DIRTBLOCK_BUILD set", linux.display());
    anyhow::ensure!(build == wb, "the Linux program is build {build} but the Windows one is build {wb}");
    anyhow::ensure!(jar.extension().is_some_and(|e| e == "jar"), "{} is not a jar", jar.display());
    let (p, pn) = hash_file(jar)?;
    let (l, ln) = hash_file(linux)?;
    let (w, wn) = hash_file(windows)?;
    let mut r = pb::Release {
        build,
        plugin_sha256: p.to_vec(),
        plugin_size: pn,
        linux_sha256: l.to_vec(),
        linux_size: ln,
        windows_sha256: w.to_vec(),
        windows_size: wn,
        made_at_ms: crate::hlc::wall_ms(),
        notes: notes.to_string(),
        signature: vec![],
    };
    sign(&key, &mut r);
    let dir = data_dir.join("release-inbox").join(build.to_string());
    std::fs::create_dir_all(&dir)?;
    std::fs::copy(jar, dir.join("plugin.jar"))?;
    std::fs::copy(linux, dir.join("linux"))?;
    std::fs::copy(windows, dir.join("windows"))?;
    // Written last: the service takes a folder only once this is there.
    let tmp = dir.join("release.tmp");
    std::fs::write(&tmp, prost::Message::encode_to_vec(&r))?;
    std::fs::rename(&tmp, dir.join("release.pb"))?;
    Ok(build)
}

/// Releases waiting in the inbox: (folder, release).
pub fn inbox(data_dir: &Path) -> Vec<(PathBuf, pb::Release)> {
    let Ok(rd) = std::fs::read_dir(data_dir.join("release-inbox")) else { return vec![] };
    let mut out = Vec::new();
    for e in rd.flatten() {
        let Ok(bytes) = std::fs::read(e.path().join("release.pb")) else { continue };
        match <pb::Release as prost::Message>::decode(bytes.as_slice()) {
            Ok(r) => out.push((e.path(), r)),
            Err(err) => tracing::error!(dir = %e.path().display(), "a release in the inbox cannot be read: {err}"),
        }
    }
    out
}

// ---- This home's update state ----

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Trial {
    pub build: u64,
    pub at_ms: i64,
    /// The game was running and is to be started again by the start script.
    pub restart: bool,
    /// What was replaced, so it can be put back.
    pub jar: Option<PathBuf>,
    pub program: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
pub struct UpState {
    /// The newest release this home has tried (never tried again).
    #[serde(default)]
    pub attempted: u64,
    /// The newest release that failed here and was rolled back.
    #[serde(default)]
    pub failed: u64,
    /// The newest release that came up here.
    #[serde(default)]
    pub installed: u64,
    /// The game's own jar, as the plugin reported it.
    #[serde(default)]
    pub plugin_jar: Option<PathBuf>,
    pub trial: Option<Trial>,
}

pub fn dir(data_dir: &Path) -> PathBuf {
    data_dir.join("update")
}

impl UpState {
    pub fn load(data_dir: &Path) -> Self {
        std::fs::read_to_string(dir(data_dir).join("state.toml")).ok().and_then(|t| toml::from_str(&t).ok()).unwrap_or_default()
    }

    pub fn save(&self, data_dir: &Path) {
        let d = dir(data_dir);
        let _ = std::fs::create_dir_all(&d);
        let tmp = d.join("state.tmp");
        let text = toml::to_string(self).unwrap_or_default();
        if std::fs::write(&tmp, text).and_then(|_| std::fs::rename(&tmp, d.join("state.toml"))).is_err() {
            tracing::error!("could not save the update state");
        }
    }

    /// The build this home counts as running, for the other homes.
    pub fn running(&self) -> u64 {
        build().max(self.installed)
    }
}

/// What the service does once its network is down.
pub enum Go {
    /// Put this release in place and start the new program.
    Swap { release: pb::Release, jar: Option<PathBuf>, program: Option<PathBuf>, restart: bool },
    /// The new release failed here: put the old files back and start the old program.
    Rollback(String),
}

/// The program's own path and arguments, taken at start (before any file is renamed).
pub struct Me {
    pub exe: PathBuf,
    pub args: Vec<std::ffi::OsString>,
}

static ME: std::sync::OnceLock<Me> = std::sync::OnceLock::new();

pub fn remember_me() {
    if std::env::args().nth(1).as_deref() == Some("watch-update") {
        return; // watch_main sets it to the program it watches
    }
    let exe = std::env::current_exe().unwrap_or_else(|_| PathBuf::from("dirtblock-sync"));
    let _ = ME.set(Me { exe, args: std::env::args_os().skip(1).collect() });
    // Left over from an earlier swap (Windows cannot delete a running program).
    if let Some(me) = ME.get() {
        for ext in ["old", "bad"] {
            let _ = std::fs::remove_file(sibling(&me.exe, ext));
        }
    }
}

fn me() -> &'static Me {
    ME.get().expect("remember_me runs at start")
}

fn sibling(p: &Path, ext: &str) -> PathBuf {
    let mut s = p.as_os_str().to_os_string();
    s.push(format!(".{ext}"));
    PathBuf::from(s)
}

fn backup_program(data_dir: &Path) -> PathBuf {
    dir(data_dir).join(if cfg!(windows) { "previous-sync.exe" } else { "previous-sync" })
}

fn backup_jar(data_dir: &Path) -> PathBuf {
    dir(data_dir).join("previous-plugin.jar")
}

fn staged_program(data_dir: &Path) -> PathBuf {
    dir(data_dir).join(if cfg!(windows) { "next-sync.exe" } else { "next-sync" })
}

fn make_runnable(p: &Path) -> Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(p, std::fs::Permissions::from_mode(0o755))?;
    }
    let _ = p;
    Ok(())
}

/// Copy a new program out of the file store and check that it runs and is the build it claims.
/// Runs before the countdown, so a program that cannot run never costs a restart.
pub fn stage(data_dir: &Path, src: &Path, want: u64) -> Result<PathBuf> {
    let to = staged_program(data_dir);
    std::fs::create_dir_all(dir(data_dir))?;
    std::fs::copy(src, &to)?;
    make_runnable(&to)?;
    let mut child = std::process::Command::new(&to)
        .arg("build")
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::null())
        .spawn()
        .context("the new program does not start")?;
    let started = Instant::now();
    loop {
        if child.try_wait()?.is_some() {
            break;
        }
        if started.elapsed() > Duration::from_secs(20) {
            let _ = child.kill();
            bail!("the new program did not answer within 20 seconds");
        }
        std::thread::sleep(Duration::from_millis(100));
    }
    let out = child.wait_with_output()?;
    let said = String::from_utf8_lossy(&out.stdout).trim().to_string();
    anyhow::ensure!(out.status.success() && said == want.to_string(), "the new program says it is build {said:?}, not {want}");
    Ok(to)
}

fn put(src: &Path, to: &Path) -> Result<()> {
    let tmp = sibling(to, "tmp");
    std::fs::copy(src, &tmp).with_context(|| format!("copying {}", src.display()))?;
    std::fs::rename(&tmp, to).with_context(|| format!("replacing {}", to.display()))?;
    Ok(())
}

/// Replace the running program's file: the running one is renamed aside first (Windows allows a
/// rename, not an overwrite), then removed if the system lets it.
fn replace_program(new: &Path) -> Result<()> {
    let exe = &me().exe;
    let aside = sibling(exe, "old");
    let _ = std::fs::remove_file(&aside);
    std::fs::rename(exe, &aside).context("moving the running program aside")?;
    if let Err(e) = std::fs::copy(new, exe).map_err(anyhow::Error::from).and_then(|_| make_runnable(exe)) {
        let _ = std::fs::rename(&aside, exe);
        return Err(e.context("putting the new program in place"));
    }
    let _ = std::fs::remove_file(&aside);
    Ok(())
}

fn spawn_program() -> Result<std::process::Child> {
    let m = me();
    let mut c = std::process::Command::new(&m.exe);
    c.args(&m.args).stdin(std::process::Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        c.creation_flags(0x0000_0010); // CREATE_NEW_CONSOLE: its own window, like the first start
    }
    Ok(c.spawn()?)
}

fn up_file(data_dir: &Path) -> PathBuf {
    dir(data_dir).join("up")
}

/// Called by a program once it is listening: tells the program that started it that it came up.
pub fn mark_up(data_dir: &Path) {
    let _ = std::fs::create_dir_all(dir(data_dir));
    let _ = std::fs::write(up_file(data_dir), format!("{} {}", build(), std::process::id()));
}

fn touch(p: &Path) {
    if let Err(e) = std::fs::write(p, b"") {
        tracing::error!(file = %p.display(), "could not write: {e}");
    }
}

/// Put a release in place and hand over to the new program. Never returns.
pub fn swap(data_dir: &Path, game_dir: Option<&Path>, release: pb::Release, jar_src: Option<PathBuf>, program: Option<PathBuf>, restart: bool) -> ! {
    let mut st = UpState::load(data_dir);
    st.attempted = st.attempted.max(release.build);
    let b = release.build;
    let mut trial = Trial { build: b, at_ms: crate::hlc::wall_ms(), restart, jar: None, program: false };
    let result = (|| -> Result<()> {
        if let (Some(src), Some(to)) = (&jar_src, &st.plugin_jar) {
            std::fs::copy(to, backup_jar(data_dir)).context("keeping the old plugin")?;
            put(src, to)?;
            trial.jar = Some(to.clone());
        }
        if let Some(p) = &program {
            std::fs::copy(&me().exe, backup_program(data_dir)).context("keeping the old program")?;
            replace_program(p)?;
            trial.program = true;
        }
        Ok(())
    })();
    if let Err(e) = result {
        tracing::error!("the update to build {b} could not be put in place: {e:#}");
        undo(data_dir, &trial);
        st.failed = st.failed.max(b);
        st.trial = None;
        st.save(data_dir);
        finish(game_dir, restart, false);
        restart_self("the old program again");
    }
    st.trial = Some(trial.clone());
    st.save(data_dir);
    let _ = std::fs::remove_file(up_file(data_dir));
    // This program must be gone before the new one can take the change log and the ports, so a
    // copy of it that holds neither starts the new program and watches it come up.
    let watcher = dir(data_dir).join(if cfg!(windows) { "watcher.exe" } else { "watcher" });
    let src = if trial.program { backup_program(data_dir) } else { me().exe.clone() };
    let spawned = (|| -> Result<()> {
        std::fs::copy(&src, &watcher).context("copying the watcher")?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            std::fs::set_permissions(&watcher, std::fs::Permissions::from_mode(0o755))?;
        }
        let mut c = std::process::Command::new(&watcher);
        c.arg("watch-update").arg(data_dir).arg(game_dir.map(|g| g.as_os_str().to_os_string()).unwrap_or_default());
        c.arg(&me().exe).args(&me().args).stdin(std::process::Stdio::null());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            c.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
        }
        c.spawn()?;
        Ok(())
    })();
    if let Err(e) = spawned {
        rollback_now(data_dir, game_dir, &trial, &format!("the update watcher did not start: {e:#}"));
    }
    tracing::info!(build = b, "update in place; handing over to the new program");
    std::process::exit(0);
}

/// `watch-update <data_dir> <game_dir or ""> <program> <its args...>`: started by swap, which exits
/// at once. Starts the new program and goes back to the old one if it does not come up.
pub fn watch_main(mut args: impl Iterator<Item = std::ffi::OsString>) -> Result<()> {
    let data_dir = PathBuf::from(args.next().context("data_dir")?);
    let game_dir = args.next().filter(|g| !g.is_empty()).map(PathBuf::from);
    let exe = PathBuf::from(args.next().context("program")?);
    let _ = ME.set(Me { exe, args: args.collect() });
    let st = UpState::load(&data_dir);
    let Some(trial) = st.trial.clone() else { bail!("no update on trial") };
    watch(&data_dir, game_dir.as_deref(), trial)
}

fn watch(data_dir: &Path, game_dir: Option<&Path>, trial: Trial) -> ! {
    let b = trial.build;
    tracing::info!(build = b, "update: starting the new program");
    let mut child = match spawn_program() {
        Ok(c) => c,
        Err(e) => rollback_now(data_dir, game_dir, &trial, &format!("the new program did not start: {e:#}")),
    };
    let started = Instant::now();
    loop {
        if std::fs::read_to_string(up_file(data_dir)).is_ok_and(|t| t.starts_with(&format!("{b} "))) {
            tracing::info!(build = b, "the new program is up");
            // The game starts again only now, with the new plugin, linked to the new program. The
            // hold stays until the game is ready, so a start that fails waits for the rollback.
            finish(game_dir, trial.restart, true);
            std::process::exit(0);
        }
        if let Ok(Some(status)) = child.try_wait() {
            rollback_now(data_dir, game_dir, &trial, &format!("the new program stopped at once ({status})"));
        }
        if started.elapsed() > UP_WITHIN {
            let _ = child.kill();
            let _ = child.wait();
            rollback_now(data_dir, game_dir, &trial, "the new program did not come up within a minute");
        }
        std::thread::sleep(Duration::from_millis(200));
    }
}

/// The start script may go on: start the game again if this update stopped it.
fn finish(game_dir: Option<&Path>, restart: bool, keep_hold: bool) {
    let Some(g) = game_dir else { return };
    if restart {
        touch(&g.join(RESTART_FILE));
    }
    if !keep_hold {
        let _ = std::fs::remove_file(g.join(HOLD_FILE));
    }
}

fn undo(data_dir: &Path, t: &Trial) {
    if let Some(to) = &t.jar {
        if let Err(e) = put(&backup_jar(data_dir), to) {
            tracing::error!("could not put the old plugin back: {e:#}");
        }
    }
    if t.program {
        let exe = &me().exe;
        let bad = sibling(exe, "bad");
        let _ = std::fs::remove_file(&bad);
        let _ = std::fs::rename(exe, &bad);
        if let Err(e) = std::fs::copy(backup_program(data_dir), exe).map_err(anyhow::Error::from).and_then(|_| make_runnable(exe)) {
            tracing::error!("could not put the old program back: {e:#}");
            let _ = std::fs::rename(&bad, exe);
        }
        let _ = std::fs::remove_file(&bad);
    }
}

fn restart_self(what: &str) -> ! {
    match spawn_program() {
        Ok(_) => tracing::info!("started {what}"),
        Err(e) => tracing::error!("could not start {what}: {e:#}; start it by hand"),
    }
    std::process::exit(0);
}

fn rollback_now(data_dir: &Path, game_dir: Option<&Path>, t: &Trial, why: &str) -> ! {
    tracing::error!(build = t.build, "{why}: going back to the previous version");
    undo(data_dir, t);
    let mut st = UpState::load(data_dir);
    st.failed = st.failed.max(t.build);
    st.trial = None;
    st.save(data_dir);
    finish(game_dir, t.restart, false);
    restart_self("the previous program")
}

/// Run by the new program when its trial fails (the game would not start with it). Never returns.
pub fn rollback(data_dir: &Path, game_dir: Option<&Path>, why: &str) -> ! {
    let st = UpState::load(data_dir);
    match st.trial {
        Some(t) => rollback_now(data_dir, game_dir, &t, why),
        None => {
            tracing::error!("{why}, but there is no update to go back from");
            std::process::exit(1);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn signed_releases_only() {
        let key = SecretKey::generate();
        let other = SecretKey::generate();
        let mut r = pb::Release { build: 7, plugin_sha256: vec![1; 32], plugin_size: 10, linux_sha256: vec![2; 32], linux_size: 20, ..Default::default() };
        sign(&key, &mut r);
        assert!(valid(&r, Some(&key.public())));
        assert!(!valid(&r, Some(&other.public())));
        assert!(!valid(&r, None));
        let mut changed = r.clone();
        changed.linux_sha256 = vec![3; 32];
        assert!(!valid(&changed, Some(&key.public())));
        let mut notes = r.clone();
        notes.notes = "different".into();
        assert!(!valid(&notes, Some(&key.public())));
    }

    #[test]
    fn reads_the_build_from_a_file() {
        let d = std::env::temp_dir().join(format!("dirtblock-tag-{}", std::process::id()));
        let t = format!("<<dirtblock-{}:", "build"); // made at run time, or this program would hold it
        std::fs::write(&d, format!("junk {t}>> more {t}4321>> end")).unwrap();
        assert_eq!(build_in(&d).unwrap(), 4321);
        std::fs::write(&d, b"no tag here").unwrap();
        assert!(build_in(&d).is_err());
        let _ = std::fs::remove_file(&d);
        // This test program holds its own tag.
        assert_eq!(build_in(&std::env::current_exe().unwrap()).unwrap(), build());
    }
}

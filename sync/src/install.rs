//! Putting approved plugins into the game server's plugins folder, and taking them back out.
//!
//! - Runs only after the game server shut down cleanly (it says Goodbye first), so the new set
//!   loads at the next start. Approved jars are named `voted-<name>-<hash8>.jar`; any other
//!   `voted-*.jar` there is removed, and each file's hash is checked again as it is copied.
//! - After a change, the next start is a trial. If the server crashes or stops before it is ready
//!   (or within `TRIAL_AFTER_READY_MS` after), or the server log shows a start that never became
//!   ready within `startup_timeout`, this home goes back to its previous plugins and marks the new
//!   files as failed here. Other homes are not affected.
//! - Hosts can skip plugins by name (`skip_plugins`); a failed file can be retried by command.

use crate::files::{hash_file, Files};
use crate::plugins::{hex, Hash};
use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;
use std::path::{Path, PathBuf};
use std::time::Duration;

pub const PREFIX: &str = "voted-";
const TRIAL_AFTER_READY_MS: i64 = 10 * 60 * 1000;

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct Inst {
    pub name: String,
    pub sha: String,
    #[serde(default)]
    pub config_sha: String,
}

impl Inst {
    pub fn file_name(&self) -> String {
        let safe: String = self.name.chars().map(|c| if c.is_ascii_alphanumeric() || c == '_' || c == '.' { c } else { '_' }).collect();
        format!("{PREFIX}{safe}-{}.jar", &self.sha[..8])
    }
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
pub struct Trial {
    pub installed_at_ms: i64,
    pub new_shas: Vec<String>,
    pub ready_at_ms: i64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
pub struct InstState {
    #[serde(default)]
    pub current: Vec<Inst>,
    #[serde(default)]
    pub previous: Vec<Inst>,
    #[serde(default)]
    pub failed: Vec<String>,
    pub trial: Option<Trial>,
}

/// One approved plugin and where its file is.
pub struct Wanted {
    pub inst: Inst,
    pub jar: PathBuf,
    pub config: Option<PathBuf>,
}

/// Where an installed plugin's jar and config can be found again, to put it back.
pub type Source = Box<dyn Fn(&Inst) -> Option<(PathBuf, Option<PathBuf>)> + Send>;

pub struct Installer {
    game_dir: Option<PathBuf>,
    source: Source,
    state_path: PathBuf,
    pub state: InstState,
    pub skip: Vec<String>,
    pub startup_timeout: Duration,
}

impl Installer {
    pub fn open(data_dir: &Path, game_dir: Option<PathBuf>, skip: Vec<String>, startup_timeout: Duration, source: Source) -> Self {
        let state_path = data_dir.join("installed.toml");
        let state = std::fs::read_to_string(&state_path)
            .ok()
            .and_then(|t| toml::from_str(&t).ok())
            .unwrap_or_default();
        Self { game_dir, source, state_path, state, skip, startup_timeout }
    }

    pub fn game_dir(&self) -> Option<&Path> {
        self.game_dir.as_deref()
    }

    pub fn enabled(&self) -> bool {
        self.game_dir.is_some()
    }

    pub fn propose_dir(&self) -> Option<PathBuf> {
        self.game_dir.as_ref().map(|g| g.join("plugins").join("Dirtblock").join("propose"))
    }

    fn plugins_dir(&self) -> Option<PathBuf> {
        self.game_dir.as_ref().map(|g| g.join("plugins"))
    }

    fn save(&self) {
        let text = toml::to_string(&self.state).unwrap_or_default();
        let tmp = self.state_path.with_extension("tmp");
        if std::fs::write(&tmp, text).and_then(|_| std::fs::rename(&tmp, &self.state_path)).is_err() {
            tracing::error!("could not save {}", self.state_path.display());
        }
    }

    pub fn is_failed(&self, sha: &str) -> bool {
        self.state.failed.iter().any(|f| f == sha)
    }

    pub fn skipped(&self, name: &str) -> bool {
        self.skip.iter().any(|s| s.eq_ignore_ascii_case(name))
    }

    pub fn retry(&mut self, sha: &str) -> bool {
        let before = self.state.failed.len();
        self.state.failed.retain(|f| f != sha);
        self.save();
        before != self.state.failed.len()
    }

    /// Make the plugins folder hold exactly these approved plugins (less skipped and failed ones).
    /// Returns lines worth telling the ops.
    pub fn apply(&mut self, wanted: Vec<Wanted>) -> Vec<String> {
        let mut notes = Vec::new();
        let Some(dir) = self.plugins_dir() else { return notes };
        let wanted: Vec<Wanted> = wanted
            .into_iter()
            .filter(|w| !self.skipped(&w.inst.name) && !self.is_failed(&w.inst.sha))
            .collect();
        let mut installed = Vec::new();
        for w in &wanted {
            match place(&dir, w) {
                Ok(()) => installed.push(w.inst.clone()),
                Err(e) => {
                    tracing::error!(plugin = %w.inst.name, "not installed: {e:#}");
                    notes.push(format!("{} was not installed here: {e:#}", w.inst.name));
                }
            }
        }
        let keep: BTreeSet<String> = installed.iter().map(Inst::file_name).collect();
        remove_others(&dir, &keep);
        let old: BTreeSet<&str> = self.state.current.iter().map(|i| i.sha.as_str()).collect();
        let new: BTreeSet<&str> = installed.iter().map(|i| i.sha.as_str()).collect();
        if old != new {
            let added: Vec<String> = new.difference(&old).map(|s| s.to_string()).collect();
            let removed: Vec<String> = self
                .state
                .current
                .iter()
                .filter(|i| !new.contains(i.sha.as_str()))
                .map(|i| i.name.clone())
                .collect();
            for i in &installed {
                if added.contains(&i.sha) {
                    tracing::info!(plugin = %i.name, sha = %&i.sha[..8], "installed; loads at the next start");
                    notes.push(format!("Installed {} ({}): it loads at the next start.", i.name, &i.sha[..8]));
                }
            }
            for r in &removed {
                tracing::info!(plugin = %r, "removed");
                notes.push(format!("Removed {r}."));
            }
            self.state.previous = std::mem::replace(&mut self.state.current, installed);
            self.state.trial = Some(Trial { installed_at_ms: crate::hlc::wall_ms(), new_shas: added, ready_at_ms: 0 });
        }
        self.save();
        notes
    }

    /// At startup, before the game server runs: put back any installed file that was altered or
    /// deleted, and remove `voted-*.jar` files that were not installed by vote. Adds nothing new.
    pub fn verify_current(&mut self) {
        let Some(dir) = self.plugins_dir() else { return };
        let keep: BTreeSet<String> = self.state.current.iter().map(Inst::file_name).collect();
        remove_others(&dir, &keep);
        for i in self.state.current.clone() {
            let ok = (self.source)(&i).map(|(jar, config)| place(&dir, &Wanted { inst: i.clone(), jar, config }));
            if !matches!(ok, Some(Ok(()))) {
                tracing::error!(plugin = %i.name, "an installed plugin's file is missing or altered and could not be put back; removed");
                let _ = std::fs::remove_file(dir.join(i.file_name()));
            }
        }
    }

    /// The game server finished starting.
    pub fn ready(&mut self) {
        if let Some(t) = &mut self.state.trial {
            if t.ready_at_ms == 0 {
                t.ready_at_ms = crate::hlc::wall_ms();
                tracing::info!("the server started with its new plugins");
                self.save();
            }
        }
    }

    /// The game server's link closed. `clean` = it said Goodbye first.
    pub fn game_stopped(&mut self, clean: bool, wanted: impl FnOnce() -> Vec<Wanted>) -> Vec<String> {
        let now = crate::hlc::wall_ms();
        if let Some(t) = &self.state.trial {
            let in_trial = t.ready_at_ms == 0 || now - t.ready_at_ms < TRIAL_AFTER_READY_MS;
            if !clean && in_trial {
                return self.revert(if t.ready_at_ms == 0 {
                    "the server stopped before it finished starting"
                } else {
                    "the server crashed soon after starting"
                });
            }
            if clean && t.ready_at_ms > 0 {
                self.state.trial = None;
                self.save();
            }
        }
        if clean && self.enabled() {
            return self.apply(wanted());
        }
        Vec::new()
    }

    /// Called every few seconds while the game server is not linked: a start that wrote the log
    /// after the install, then went quiet without becoming ready, failed.
    pub fn watch(&mut self, game_linked: bool) -> Vec<String> {
        let Some(t) = &self.state.trial else { return Vec::new() };
        if game_linked || t.ready_at_ms != 0 {
            return Vec::new();
        }
        let Some(log) = self.game_dir.as_ref().map(|g| g.join("logs").join("latest.log")) else { return Vec::new() };
        let Ok(modified) = std::fs::metadata(&log).and_then(|m| m.modified()) else { return Vec::new() };
        let modified_ms = modified.duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(0);
        let quiet = crate::hlc::wall_ms() - modified_ms;
        if modified_ms > t.installed_at_ms && quiet > self.startup_timeout.as_millis() as i64 {
            return self.revert("the server started but never became ready");
        }
        Vec::new()
    }

    fn revert(&mut self, why: &str) -> Vec<String> {
        let Some(t) = self.state.trial.take() else { return Vec::new() };
        let Some(dir) = self.plugins_dir() else { return Vec::new() };
        let bad: Vec<String> = self.state.current.iter().filter(|i| t.new_shas.contains(&i.sha)).map(|i| i.name.clone()).collect();
        for s in &t.new_shas {
            if !self.is_failed(s) {
                self.state.failed.push(s.clone());
            }
        }
        let prev = std::mem::take(&mut self.state.previous);
        let keep: BTreeSet<String> = prev.iter().map(Inst::file_name).collect();
        remove_others(&dir, &keep);
        // Put back any previous file that the new set replaced.
        let mut notes = Vec::new();
        for i in &prev {
            let back = (self.source)(i).map(|(jar, config)| Wanted { inst: i.clone(), jar, config });
            let placed = back.map(|w| place(&dir, &w));
            if !matches!(placed, Some(Ok(()))) {
                notes.push(format!("{} could not be put back: its file is missing.", i.name));
            }
        }
        self.state.current = prev;
        self.save();
        let names = if bad.is_empty() { "the new plugins".to_string() } else { bad.join(", ") };
        tracing::error!(%why, plugins = %names, "went back to the previous plugins");
        notes.insert(
            0,
            format!("{why}: went back to the previous plugins. {names} turned off at this home only (/dirtblock plugins retry <id> to try again)."),
        );
        notes
    }
}

fn place(dir: &Path, w: &Wanted) -> Result<()> {
    let target = dir.join(w.inst.file_name());
    let want = w.inst.sha.as_str();
    if target.exists() {
        if hex(&hash_file(&target)?.0) == want {
            return place_config(dir, w);
        }
        tracing::warn!(file = %target.display(), "an installed plugin was altered; replacing it");
        remove_file(&target)?;
    }
    let tmp = dir.join(format!(".{}.tmp", w.inst.file_name()));
    std::fs::copy(&w.jar, &tmp).with_context(|| format!("copying {}", w.jar.display()))?;
    let got = hex(&hash_file(&tmp)?.0);
    if got != want {
        let _ = std::fs::remove_file(&tmp);
        anyhow::bail!("its file does not match the approved hash");
    }
    std::fs::rename(&tmp, &target)?;
    place_config(dir, w)
}

fn place_config(dir: &Path, w: &Wanted) -> Result<()> {
    let Some(src) = &w.config else { return Ok(()) };
    let folder = dir.join(&w.inst.name);
    std::fs::create_dir_all(&folder)?;
    let target = folder.join("config.yml");
    if target.exists() && hex(&hash_file(&target)?.0) == w.inst.config_sha {
        return Ok(());
    }
    std::fs::copy(src, &target)?;
    anyhow::ensure!(hex(&hash_file(&target)?.0) == w.inst.config_sha, "its config does not match the approved hash");
    Ok(())
}

/// On Windows a jar stays locked until the game's Java process has fully exited, which can be a
/// moment after its link closes: try again for a few seconds.
fn remove_file(path: &Path) -> std::io::Result<()> {
    #[cfg(windows)]
    for _ in 0..20 {
        match std::fs::remove_file(path) {
            Err(e) if e.kind() == std::io::ErrorKind::PermissionDenied => std::thread::sleep(std::time::Duration::from_millis(250)),
            r => return r,
        }
    }
    std::fs::remove_file(path)
}

fn remove_others(dir: &Path, keep: &BTreeSet<String>) {
    let Ok(rd) = std::fs::read_dir(dir) else { return };
    for e in rd.flatten() {
        let name = e.file_name().to_string_lossy().to_string();
        if name.starts_with(PREFIX) && name.ends_with(".jar") && !keep.contains(&name) {
            if let Err(err) = remove_file(&e.path()) {
                tracing::error!(file = %name, "could not remove: {err}");
            }
        }
    }
}

/// Find a no-share plugin's jar: a host supplies it in the propose folder.
pub fn find_by_hash(files: &Files, propose_dir: Option<&Path>, h: &Hash) -> Option<PathBuf> {
    if files.has(h) {
        return Some(files.path(h));
    }
    let rd = std::fs::read_dir(propose_dir?).ok()?;
    for e in rd.flatten() {
        let p = e.path();
        if p.extension().is_some_and(|x| x == "jar") && hash_file(&p).ok().is_some_and(|(got, _)| &got == h) {
            return Some(p);
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(name: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("dirtblock-inst-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&d);
        std::fs::create_dir_all(d.join("game/plugins")).unwrap();
        std::fs::create_dir_all(d.join("data")).unwrap();
        d
    }

    fn wanted(d: &Path, name: &str, body: &[u8]) -> Wanted {
        let src = d.join(format!("{name}.jar"));
        std::fs::write(&src, body).unwrap();
        let (h, _) = hash_file(&src).unwrap();
        Wanted { inst: Inst { name: name.into(), sha: hex(&h), config_sha: String::new() }, jar: src, config: None }
    }

    fn src(d: &Path) -> Source {
        let d = d.to_path_buf();
        Box::new(move |i: &Inst| Some((d.join(format!("{}.jar", i.name)), None)))
    }

    fn jars(d: &Path) -> Vec<String> {
        let mut v: Vec<String> = std::fs::read_dir(d.join("game/plugins"))
            .unwrap()
            .flatten()
            .map(|e| e.file_name().to_string_lossy().to_string())
            .filter(|n| n.ends_with(".jar"))
            .collect();
        v.sort();
        v
    }

    #[test]
    fn install_crash_revert() {
        let d = tmp("revert");
        std::fs::write(d.join("game/plugins/voted-Stray-00000000.jar"), b"unapproved").unwrap();
        std::fs::write(d.join("game/plugins/dirtblock.jar"), b"ours").unwrap();
        let mut i = Installer::open(&d.join("data"), Some(d.join("game")), vec![], Duration::from_secs(1), src(&d));
        i.apply(vec![wanted(&d, "Good", b"good")]);
        // The unapproved file is gone, our own jar untouched
        assert_eq!(jars(&d).len(), 2);
        assert!(jars(&d).contains(&"dirtblock.jar".to_string()));
        i.ready();
        i.game_stopped(true, || vec![wanted(&d, "Good", b"good"), wanted(&d, "Bad", b"bad")]);
        assert_eq!(jars(&d).len(), 3);
        // The next start crashes before it is ready
        let notes = i.game_stopped(false, Vec::new);
        assert!(notes[0].contains("Bad"), "{notes:?}");
        let j = jars(&d);
        assert_eq!(j.len(), 2, "{j:?}");
        assert!(j.iter().any(|n| n.starts_with("voted-Good")));
        // Bad stays off here at the next clean stop, Good stays
        i.game_stopped(true, || vec![wanted(&d, "Good", b"good"), wanted(&d, "Bad", b"bad")]);
        assert_eq!(jars(&d).len(), 2);
        // An update to Good that crashes: the old Good comes back
        i.ready();
        let old = jars(&d);
        i.game_stopped(true, || vec![wanted(&d, "Good", b"good v2")]);
        assert_ne!(jars(&d), old);
        std::fs::write(d.join("Good.jar"), b"good").unwrap(); // the source of the old version
        i.game_stopped(false, Vec::new);
        assert_eq!(jars(&d), old);
        let _ = std::fs::remove_dir_all(&d);
    }

    #[test]
    fn altered_installed_file_is_replaced_and_skip_works() {
        let d = tmp("alter");
        let mut i = Installer::open(&d.join("data"), Some(d.join("game")), vec!["Skipme".into()], Duration::from_secs(1), src(&d));
        let w = wanted(&d, "Good", b"good");
        let target = d.join("game/plugins").join(w.inst.file_name());
        i.apply(vec![w, wanted(&d, "Skipme", b"x")]);
        assert_eq!(std::fs::read(&target).unwrap(), b"good");
        std::fs::write(&target, b"tampered").unwrap();
        i.apply(vec![wanted(&d, "Good", b"good")]);
        assert_eq!(std::fs::read(&target).unwrap(), b"good");
        assert_eq!(jars(&d).len(), 1);
        // A source that does not match its hash is never installed
        let mut bad = wanted(&d, "Other", b"real");
        std::fs::write(&bad.jar, b"swapped").unwrap();
        bad.inst.name = "Other".into();
        let notes = i.apply(vec![wanted(&d, "Good", b"good"), bad]);
        assert!(notes.iter().any(|n| n.contains("does not match")), "{notes:?}");
        assert_eq!(jars(&d).len(), 1);
        let _ = std::fs::remove_dir_all(&d);
    }
}

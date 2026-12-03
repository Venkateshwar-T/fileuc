use crate::updater::PendingUpdate;
use serde::{Deserialize, Serialize};
use std::path::PathBuf;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum OutputMode {
    NextToOriginal,
    CustomFolder(PathBuf),
}

impl Default for OutputMode {
    fn default() -> Self {
        OutputMode::NextToOriginal
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ThemeChoice {
    System,
    Dark,
    Light,
}

impl Default for ThemeChoice {
    fn default() -> Self {
        ThemeChoice::System
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum HudStyleChoice {
    Donut,
    Pill,
}

impl Default for HudStyleChoice {
    fn default() -> Self {
        HudStyleChoice::Donut
    }
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairedDeviceRecord {
    pub device_id: String,
    pub device_name: String,
    pub token_hash_hex: String,
    pub paired_at_unix: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppSettings {
    #[serde(default = "default_trigger_modifier")]
    pub trigger_modifier: String,
    #[serde(default = "default_qr_shortcut")]
    pub qr_shortcut: String,
    #[serde(default = "default_search_shortcut")]
    pub search_shortcut: String,
    #[serde(default)]
    pub receive_shortcut: String,
    #[serde(default)]
    pub receive_folder: Option<PathBuf>,
    #[serde(default)]
    pub hud_style: HudStyleChoice,
    #[serde(default)]
    pub output_mode: OutputMode,
    #[serde(default)]
    pub theme: ThemeChoice,
    #[serde(default = "default_accent_color")]
    pub accent_color: String,
    #[serde(default = "default_true")]
    pub auto_start: bool,
    #[serde(default = "default_true")]
    pub show_tray_icon: bool,
    #[serde(default = "default_true")]
    pub service_enabled: bool,
    #[serde(default)]
    pub ffmpeg_path: Option<PathBuf>,
    #[serde(default)]
    pub pending_update: Option<PendingUpdate>,
    #[serde(default)]
    pub detailed_progress: bool,
    #[serde(default)]
    pub sync_device_id: String,
    #[serde(default)]
    pub paired_devices: Vec<PairedDeviceRecord>,
    #[serde(default)]
    pub mobile_sync_port: Option<u16>,
}

fn default_trigger_modifier() -> String {
    "Ctrl".to_string()
}

fn default_qr_shortcut() -> String {
    "Ctrl+Shift+Q".to_string()
}

fn default_search_shortcut() -> String {
    "Ctrl+Space".to_string()
}

fn default_accent_color() -> String {
    "#7C5CFC".to_string()
}

pub fn default_receive_folder() -> PathBuf {
    if let Ok(profile) = std::env::var("USERPROFILE") {
        let p = PathBuf::from(profile);
        if !p.as_os_str().is_empty() {
            return p.join("Documents").join("FileUC Received");
        }
    }
    if let Ok(home) = std::env::var("HOME") {
        let p = PathBuf::from(home);
        if !p.as_os_str().is_empty() {
            return p.join("Documents").join("FileUC Received");
        }
    }
    PathBuf::from("FileUC Received")
}

impl AppSettings {
    pub fn effective_receive_folder(&self) -> PathBuf {
        self.receive_folder
            .as_ref()
            .filter(|p| !p.as_os_str().is_empty())
            .cloned()
            .unwrap_or_else(default_receive_folder)
    }
}

impl Default for AppSettings {
    fn default() -> Self {
        Self {
            trigger_modifier: default_trigger_modifier(),
            qr_shortcut: default_qr_shortcut(),
            search_shortcut: default_search_shortcut(),
            receive_shortcut: String::new(),
            receive_folder: None,
            hud_style: HudStyleChoice::default(),
            output_mode: OutputMode::default(),
            theme: ThemeChoice::default(),
            accent_color: default_accent_color(),
            auto_start: true,
            show_tray_icon: true,
            service_enabled: true,
            ffmpeg_path: None,
            pending_update: None,
            detailed_progress: false,
            sync_device_id: String::new(),
            paired_devices: Vec::new(),
            mobile_sync_port: None,
        }
    }
}

pub struct SettingsStore {
    path: PathBuf,
}

impl Default for SettingsStore {
    fn default() -> Self {
        Self::new(Self::default_path())
    }
}

impl SettingsStore {
    pub fn new(path: PathBuf) -> Self {
        Self { path }
    }

    pub fn default_path() -> PathBuf {
        let app_data = std::env::var("APPDATA").unwrap_or_else(|_| ".".into());
        PathBuf::from(app_data).join("FileUC").join("settings.json")
    }

    fn lock_path(&self) -> PathBuf {
        match self.path.file_name().and_then(|n| n.to_str()) {
            Some(name) => self.path.with_file_name(format!("{name}.lock")),
            None => self.path.with_extension("lock"),
        }
    }

    fn with_lock<T, F: FnOnce() -> T>(&self, f: F) -> std::io::Result<T> {
        if let Some(parent) = self.path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let lock_file = std::fs::OpenOptions::new()
            .read(true)
            .write(true)
            .create(true)
            .open(self.lock_path())?;

        #[cfg(windows)]
        {
            use std::os::windows::io::AsRawHandle;
            use windows::Win32::Foundation::HANDLE;
            use windows::Win32::Storage::FileSystem::{
                LockFileEx, UnlockFileEx, LOCKFILE_EXCLUSIVE_LOCK,
            };
            use windows::Win32::System::IO::OVERLAPPED;

            struct LockGuard {
                handle: HANDLE,
            }
            impl Drop for LockGuard {
                fn drop(&mut self) {
                    let mut overlapped = OVERLAPPED::default();
                    unsafe {
                        let _ = UnlockFileEx(self.handle, 0, u32::MAX, u32::MAX, &mut overlapped);
                    }
                }
            }

            let handle = HANDLE(lock_file.as_raw_handle() as _);
            let mut overlapped = OVERLAPPED::default();
            unsafe {
                LockFileEx(
                    handle,
                    LOCKFILE_EXCLUSIVE_LOCK,
                    0,
                    u32::MAX,
                    u32::MAX,
                    &mut overlapped,
                )
                .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e.to_string()))?;
            }
            let _guard = LockGuard { handle };
            Ok(f())
        }
        #[cfg(not(windows))]
        {
            let _ = lock_file;
            Ok(f())
        }
    }

    fn load_unlocked(&self) -> AppSettings {
        if !self.path.exists() {
            return AppSettings::default();
        }
        let data = match std::fs::read_to_string(&self.path) {
            Ok(d) => d,
            Err(_) => return AppSettings::default(),
        };
        let mut settings: AppSettings = serde_json::from_str(&data).unwrap_or_default();
        if let Some(ref pending) = settings.pending_update {
            if !crate::updater::is_newer_version(&pending.version, env!("CARGO_PKG_VERSION")) {
                settings.pending_update = None;
                let _ = self.save_unlocked(&settings);
            }
        }
        settings
    }

    fn save_unlocked(&self, settings: &AppSettings) -> Result<(), std::io::Error> {
        let json = serde_json::to_string_pretty(settings)
            .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e))?;
        fileuc_types::atomic_write_file(&self.path, json.as_bytes())
    }

    pub fn load(&self) -> AppSettings {
        self.with_lock(|| self.load_unlocked())
            .unwrap_or_else(|_| self.load_unlocked())
    }

    pub fn save(&self, settings: &AppSettings) -> Result<(), std::io::Error> {
        self.with_lock(|| self.save_unlocked(settings))?
    }

    pub fn update<F, R>(&self, mutator: F) -> Result<(AppSettings, R), std::io::Error>
    where
        F: FnOnce(&mut AppSettings) -> R,
    {
        self.with_lock(|| {
            let mut st = self.load_unlocked();
            let res = mutator(&mut st);
            self.save_unlocked(&st)?;
            Ok((st, res))
        })?
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_settings_store_concurrent_update_preserves_devices() {
        let dir = tempfile::tempdir().unwrap();
        let store_path = dir.path().join("settings.json");
        let store = std::sync::Arc::new(SettingsStore::new(store_path));

        let mut handles = Vec::new();
        for i in 0..8u64 {
            let st_ref = store.clone();
            handles.push(std::thread::spawn(move || {
                let _ = st_ref.update(|s| {
                    s.paired_devices.push(PairedDeviceRecord {
                        device_id: format!("dev-{i}"),
                        device_name: format!("Phone {i}"),
                        token_hash_hex: format!("hash-{i}"),
                        paired_at_unix: i,
                    });
                });
            }));
        }
        for h in handles {
            h.join().unwrap();
        }
        let final_st = store.load();
        assert_eq!(final_st.paired_devices.len(), 8);
    }
}

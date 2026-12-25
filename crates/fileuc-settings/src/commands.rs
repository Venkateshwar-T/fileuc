use crate::plugin_manager;
use crate::store::{AppSettings, SettingsStore};
use fileuc_types::{
    local_state_dir, ActiveConversionInfo, IpcMessage, MobileDownloadUiState, MobilePairingUiState,
};
use serde::Serialize;
use tauri::Emitter;
use windows::core::w;
use windows::Win32::Foundation::CloseHandle;
use windows::Win32::System::Memory::{
    MapViewOfFile, OpenFileMappingW, UnmapViewOfFile, FILE_MAP_READ,
};

fn try_notify_daemon(msg: IpcMessage) -> Result<(), String> {
    let payload = serde_json::to_vec(&msg).map_err(|e| e.to_string())?;
    let mut file = std::fs::OpenOptions::new()
        .write(true)
        .open(r"\\.\pipe\fileuc_ipc_pipe")
        .map_err(|_| "FileUC background service is not running.".to_string())?;
    use std::io::Write;
    file.write_all(&payload).map_err(|e| e.to_string())
}

pub fn notify_daemon(msg: IpcMessage) {
    let _ = try_notify_daemon(msg);
}

#[derive(Serialize)]
pub struct PluginStatus {
    pub ffmpeg_installed: bool,
    pub docx_installed: bool,
}

#[derive(Clone, Serialize)]
pub struct PluginProgressPayload {
    pub name: String,
    pub progress: f32,
    pub text: String,
    pub done: bool,
    pub error: Option<String>,
}

#[tauri::command]
pub fn get_system_theme() -> String {
    if crate::is_system_dark_mode() {
        "Dark".to_string()
    } else {
        "Light".to_string()
    }
}

#[tauri::command]
pub fn get_initial_tab() -> i32 {
    crate::INITIAL_TAB.load(std::sync::atomic::Ordering::Relaxed)
}

#[tauri::command]
pub fn get_settings() -> Result<AppSettings, String> {
    Ok(SettingsStore::default().load())
}

#[tauri::command]
pub fn save_settings(new_settings: AppSettings) -> Result<(), String> {
    let store = SettingsStore::default();
    store
        .update(|st| {
            // Preserve runtime/sync fields mutated asynchronously by daemon / dedicated endpoints
            let preserved_devices = std::mem::take(&mut st.paired_devices);
            let preserved_service = st.service_enabled;
            let preserved_sync_id = std::mem::take(&mut st.sync_device_id);
            let preserved_pending = st.pending_update.take();

            *st = new_settings.clone();
            st.paired_devices = preserved_devices;
            st.service_enabled = preserved_service;
            if st.sync_device_id.trim().is_empty() {
                st.sync_device_id = preserved_sync_id;
            }
            if st.pending_update.is_none() {
                st.pending_update = preserved_pending;
            }
        })
        .map_err(|e| e.to_string())?;
    let _ = crate::autostart::set_auto_start(new_settings.auto_start);
    notify_daemon(IpcMessage::ReloadSettings);
    Ok(())
}

#[tauri::command]
pub fn toggle_service(enabled: bool) -> Result<(), String> {
    let store = SettingsStore::default();
    store
        .update(|st| {
            st.service_enabled = enabled;
        })
        .map_err(|e| e.to_string())?;
    try_notify_daemon(IpcMessage::ToggleService(enabled))
}

#[tauri::command]
pub fn get_plugin_status() -> Result<PluginStatus, String> {
    Ok(PluginStatus {
        ffmpeg_installed: plugin_manager::is_ffmpeg_installed(),
        docx_installed: plugin_manager::is_docx_installed(),
    })
}

#[tauri::command]
pub fn install_plugin(app: tauri::AppHandle, name: String) -> Result<(), String> {
    let app_handle = app.clone();
    let plugin_name = name.clone();

    std::thread::spawn(move || {
        let n = plugin_name.clone();
        let app_cb = app_handle.clone();
        let progress_cb = move |progress: f32, text: &str| {
            let _ = app_cb.emit(
                "plugin-progress",
                PluginProgressPayload {
                    name: n.clone(),
                    progress,
                    text: text.to_string(),
                    done: false,
                    error: None,
                },
            );
        };

        let result = if plugin_name == "ffmpeg" {
            plugin_manager::install_ffmpeg(progress_cb)
        } else {
            plugin_manager::install_docx(progress_cb)
        };

        match result {
            Ok(()) => {
                let _ = app_handle.emit(
                    "plugin-progress",
                    PluginProgressPayload {
                        name: plugin_name,
                        progress: 1.0,
                        text: "Installation complete".to_string(),
                        done: true,
                        error: None,
                    },
                );
            }
            Err(e) => {
                let _ = app_handle.emit(
                    "plugin-progress",
                    PluginProgressPayload {
                        name: plugin_name,
                        progress: 0.0,
                        text: e.clone(),
                        done: true,
                        error: Some(e),
                    },
                );
            }
        }
    });

    Ok(())
}

#[tauri::command]
pub fn uninstall_plugin(name: String) -> Result<(), String> {
    if name == "ffmpeg" {
        plugin_manager::uninstall_ffmpeg().map_err(|e| e.to_string())?;
    } else {
        plugin_manager::uninstall_docx().map_err(|e| e.to_string())?;
    }
    Ok(())
}

#[tauri::command]
pub fn check_for_updates(force: bool) -> Result<crate::updater::UpdateCheckResponse, String> {
    Ok(crate::updater::check_for_updates_internal(force))
}

#[tauri::command]
pub fn open_release_url(url: String) -> Result<(), String> {
    crate::updater::open_url_in_browser(&url)
}

#[tauri::command]
pub fn install_update_now(app_handle: tauri::AppHandle, download_url: String) -> Result<(), String> {
    crate::updater::download_and_install_update(app_handle, download_url)
}

#[tauri::command]
pub fn get_active_conversion() -> Option<ActiveConversionInfo> {
    unsafe {
        let handle = match OpenFileMappingW(FILE_MAP_READ.0, false, w!("Local\\FileUC_Conversion_State")) {
            Ok(h) => h,
            Err(_) => return None,
        };
        let view = MapViewOfFile(handle, FILE_MAP_READ, 0, 0, 1024);
        if view.Value.is_null() {
            let _ = CloseHandle(handle);
            return None;
        }

        let byte_ptr = view.Value as *const u8;
        let magic = *(byte_ptr as *const u32);
        if magic != 0x46494C45 {
            let _ = UnmapViewOfFile(view);
            let _ = CloseHandle(handle);
            return None;
        }

        std::sync::atomic::fence(std::sync::atomic::Ordering::Acquire);
        let is_active = *byte_ptr.add(4) == 1;
        if !is_active {
            let _ = UnmapViewOfFile(view);
            let _ = CloseHandle(handle);
            return None;
        }

        let progress_permille = *(byte_ptr.add(8) as *const u32);
        let progress = (progress_permille as f32 / 1000.0).clamp(0.0, 1.0);

        let action_len = (*(byte_ptr.add(12) as *const u32) as usize).min(32);
        let action_slice = std::slice::from_raw_parts(byte_ptr.add(16), action_len);
        let action_display = std::str::from_utf8(action_slice).unwrap_or("").to_string();

        let eta_len = (*(byte_ptr.add(48) as *const u32) as usize).min(32);
        let eta_slice = std::slice::from_raw_parts(byte_ptr.add(52), eta_len);
        let eta_text = std::str::from_utf8(eta_slice).unwrap_or("").to_string();

        let summary_len = (*(byte_ptr.add(84) as *const u32) as usize).min(424);
        let summary_slice = std::slice::from_raw_parts(byte_ptr.add(88), summary_len);
        let file_summary = std::str::from_utf8(summary_slice).unwrap_or("").to_string();

        let _ = UnmapViewOfFile(view);
        let _ = CloseHandle(handle);

        Some(ActiveConversionInfo {
            is_active: true,
            file_summary,
            action_display,
            progress,
            eta_text,
        })
    }
}

#[tauri::command]
pub fn cancel_active_conversion() -> Result<(), String> {
    notify_daemon(IpcMessage::CancelActiveConversion);
    Ok(())
}

#[tauri::command]
pub fn pick_receive_folder() -> Result<Option<String>, String> {
    std::thread::spawn(|| -> Result<Option<String>, String> {
        unsafe {
            use windows::Win32::System::Com::{
                CoCreateInstance, CoInitializeEx, CoTaskMemFree, CoUninitialize, CLSCTX_ALL,
                COINIT_APARTMENTTHREADED,
            };
            use windows::Win32::UI::Shell::{
                FileOpenDialog, IFileOpenDialog, FOS_FORCEFILESYSTEM, FOS_NOCHANGEDIR,
                FOS_PICKFOLDERS, SIGDN_FILESYSPATH,
            };

            let hr_init = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
            let did_init = hr_init.is_ok();

            let result = (|| -> Result<Option<String>, String> {
                let dialog: IFileOpenDialog =
                    CoCreateInstance(&FileOpenDialog, None, CLSCTX_ALL)
                        .map_err(|e| format!("Failed to open folder dialog: {e}"))?;

                let mut opts = dialog.GetOptions().unwrap_or_default();
                opts |= FOS_PICKFOLDERS | FOS_FORCEFILESYSTEM | FOS_NOCHANGEDIR;
                let _ = dialog.SetOptions(opts);
                let _ = dialog.SetTitle(w!("Select Default Receive Folder"));

                match dialog.Show(None) {
                    Ok(()) => {
                        let item = dialog
                            .GetResult()
                            .map_err(|e| format!("Failed to read selected folder: {e}"))?;
                        let pwstr = item
                            .GetDisplayName(SIGDN_FILESYSPATH)
                            .map_err(|e| format!("Failed to read folder path: {e}"))?;
                        let path_str = pwstr.to_string().unwrap_or_default();
                        CoTaskMemFree(Some(pwstr.as_ptr() as *const _));
                        if path_str.is_empty() {
                            Ok(None)
                        } else {
                            Ok(Some(path_str))
                        }
                    }
                    Err(_) => Ok(None),
                }
            })();

            if did_init {
                CoUninitialize();
            }

            result
        }
    })
    .join()
    .map_err(|_| "Folder picker thread panicked".to_string())?
}

#[tauri::command]
pub fn start_mobile_download_server() -> Result<(), String> {
    try_notify_daemon(IpcMessage::StartMobileDownloadServer)
}

#[tauri::command]
pub fn stop_mobile_download_server() -> Result<(), String> {
    notify_daemon(IpcMessage::StopMobileDownloadServer);
    Ok(())
}

#[tauri::command]
pub fn save_mobile_apk() -> Result<Option<String>, String> {
    let version = env!("CARGO_PKG_VERSION");
    let default_name = format!("FileUC-Mobile-v{version}.apk");
    let selected = std::thread::spawn(move || -> Result<Option<String>, String> {
        #[cfg(not(windows))]
        {
            let _ = default_name;
            Ok(None)
        }
        #[cfg(windows)]
        unsafe {
            use windows::core::{w, HSTRING};
            use windows::Win32::System::Com::{
                CoCreateInstance, CoInitializeEx, CoTaskMemFree, CoUninitialize, CLSCTX_ALL,
                COINIT_APARTMENTTHREADED,
            };
            use windows::Win32::UI::Shell::Common::COMDLG_FILTERSPEC;
            use windows::Win32::UI::Shell::{
                FileSaveDialog, IFileSaveDialog, FOS_FORCEFILESYSTEM, FOS_NOCHANGEDIR,
                FOS_OVERWRITEPROMPT, SIGDN_FILESYSPATH,
            };

            let hr_init = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
            let did_init = hr_init.is_ok();

            let result = (|| -> Result<Option<String>, String> {
                let dialog: IFileSaveDialog =
                    CoCreateInstance(&FileSaveDialog, None, CLSCTX_ALL)
                        .map_err(|e| format!("Failed to open save dialog: {e}"))?;

                let mut opts = dialog.GetOptions().unwrap_or_default();
                opts |= FOS_FORCEFILESYSTEM | FOS_NOCHANGEDIR | FOS_OVERWRITEPROMPT;
                let _ = dialog.SetOptions(opts);
                let _ = dialog.SetTitle(w!("Save FileUC Android App"));

                let filters = [COMDLG_FILTERSPEC {
                    pszName: w!("Android Package (*.apk)"),
                    pszSpec: w!("*.apk"),
                }];
                let _ = dialog.SetFileTypes(&filters);
                let _ = dialog.SetDefaultExtension(w!("apk"));
                let fname = HSTRING::from(default_name);
                let _ = dialog.SetFileName(&fname);

                match dialog.Show(None) {
                    Ok(()) => {
                        let item = dialog
                            .GetResult()
                            .map_err(|e| format!("Failed to read selected path: {e}"))?;
                        let pwstr = item
                            .GetDisplayName(SIGDN_FILESYSPATH)
                            .map_err(|e| format!("Failed to read save path: {e}"))?;
                        let mut path_str = pwstr.to_string().unwrap_or_default();
                        CoTaskMemFree(Some(pwstr.as_ptr() as *const _));
                        if path_str.is_empty() {
                            return Ok(None);
                        }
                        if !path_str.to_ascii_lowercase().ends_with(".apk") {
                            path_str.push_str(".apk");
                        }
                        Ok(Some(path_str))
                    }
                    Err(_) => Ok(None),
                }
            })();

            if did_init {
                CoUninitialize();
            }

            result
        }
    })
    .join()
    .map_err(|_| "Save dialog thread panicked".to_string())??;

    let Some(dest_path) = selected else {
        return Ok(None);
    };

    try_notify_daemon(IpcMessage::SaveMobileApk(dest_path.clone()))?;
    Ok(Some(dest_path))
}

#[tauri::command]
pub fn get_mobile_download_state() -> Result<MobileDownloadUiState, String> {
    let path = local_state_dir().join("mobile_download_state.json");
    if let Ok(raw) = std::fs::read_to_string(&path) {
        if let Ok(parsed) = serde_json::from_str::<MobileDownloadUiState>(&raw) {
            if parsed.active && parsed.expires_at_unix > 0 {
                let now_unix = std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .unwrap_or_default()
                    .as_secs();
                if now_unix >= parsed.expires_at_unix {
                    let _ = std::fs::remove_file(&path);
                    return Ok(MobileDownloadUiState {
                        available: parsed.available,
                        ..Default::default()
                    });
                }
            }
            return Ok(parsed);
        }
    }
    Ok(MobileDownloadUiState {
        available: false,
        ..Default::default()
    })
}

#[tauri::command]
pub fn start_mobile_pairing() -> Result<(), String> {
    let st = SettingsStore::default().load();
    if st.paired_devices.len() >= 2 {
        return Err("Maximum 2 mobile devices can be paired. Unpair an existing device first.".into());
    }
    try_notify_daemon(IpcMessage::StartMobilePairing)
}

#[tauri::command]
pub fn consume_requested_tab() -> Option<i32> {
    let path = local_state_dir().join("requested_tab.txt");
    let raw = std::fs::read_to_string(&path).ok()?;
    let _ = std::fs::remove_file(&path);
    raw.trim().parse::<i32>().ok()
}

#[tauri::command]
pub fn stop_mobile_pairing() -> Result<(), String> {
    notify_daemon(IpcMessage::StopMobilePairing);
    Ok(())
}

#[tauri::command]
pub fn get_mobile_pairing_state() -> Result<MobilePairingUiState, String> {
    let path = local_state_dir().join("pairing_state.json");
    if let Ok(raw) = std::fs::read_to_string(&path) {
        if let Ok(mut parsed) = serde_json::from_str::<MobilePairingUiState>(&raw) {
            if parsed.active && parsed.expires_at_unix > 0 {
                let now_unix = std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .unwrap_or_default()
                    .as_secs();
                if now_unix >= parsed.expires_at_unix {
                    let _ = std::fs::remove_file(&path);
                    notify_daemon(IpcMessage::StopMobilePairing);
                    return Ok(MobilePairingUiState::default());
                }
                parsed.expires_in_secs = parsed.expires_at_unix - now_unix;
            }
            return Ok(parsed);
        }
    }
    Ok(MobilePairingUiState::default())
}

#[tauri::command]
pub fn get_mobile_presence() -> Result<Vec<String>, String> {
    let path = local_state_dir().join("mobile_presence.json");
    if let Ok(raw) = std::fs::read_to_string(path) {
        if let Ok(parsed) = serde_json::from_str::<Vec<String>>(&raw) {
            return Ok(parsed);
        }
    }
    Ok(Vec::new())
}

#[tauri::command]
pub fn unpair_mobile_device(device_id: String) -> Result<(), String> {
    let store = SettingsStore::default();
    store
        .update(|st| {
            st.paired_devices.retain(|d| d.device_id != device_id);
        })
        .map_err(|e| e.to_string())?;
    notify_daemon(IpcMessage::UnpairMobileDevice(device_id));
    Ok(())
}

#[tauri::command]
pub fn rename_mobile_device(device_id: String, new_name: String) -> Result<(), String> {
    let trimmed = new_name.trim().to_string();
    if trimmed.is_empty() {
        return Err("Device name cannot be empty".to_string());
    }
    let store = SettingsStore::default();
    store
        .update(|st| {
            for d in &mut st.paired_devices {
                if d.device_id == device_id {
                    d.device_name = trimmed.clone();
                }
            }
        })
        .map_err(|e| e.to_string())?;
    notify_daemon(IpcMessage::RenameMobileDevice(device_id, trimmed));
    Ok(())
}

#[tauri::command]
pub fn get_paired_devices() -> Vec<crate::store::PairedDeviceRecord> {
    SettingsStore::default().load().paired_devices
}

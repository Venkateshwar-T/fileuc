pub mod autostart;
pub mod commands;
pub mod plugin_manager;
pub mod store;
pub mod updater;

use std::sync::atomic::{AtomicI32, Ordering};
use std::sync::Mutex;
use store::AppSettings;

pub static INITIAL_TAB: AtomicI32 = AtomicI32::new(0);
static SETTINGS_PID: Mutex<Option<u32>> = Mutex::new(None);

fn requested_tab_file() -> std::path::PathBuf {
    fileuc_types::local_state_dir().join("requested_tab.txt")
}

#[cfg(windows)]
fn find_owned_settings_hwnd() -> Option<(windows::Win32::Foundation::HWND, u32)> {
    use windows::Win32::Foundation::CloseHandle;
    use windows::Win32::System::Threading::{
        OpenProcess, QueryFullProcessImageNameW, PROCESS_NAME_FORMAT,
        PROCESS_QUERY_LIMITED_INFORMATION,
    };
    use windows::Win32::UI::WindowsAndMessaging::{FindWindowW, GetWindowThreadProcessId};
    use windows::core::w;

    let current_exe = std::env::current_exe().ok()?;
    unsafe {
        let hwnd = FindWindowW(None, w!("FileUC")).ok()?;
        if hwnd.is_invalid() {
            return None;
        }
        let mut pid: u32 = 0;
        GetWindowThreadProcessId(hwnd, Some(&mut pid));
        if pid == 0 {
            return None;
        }
        if let Ok(proc_h) = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid) {
            let mut buf = [0u16; 1024];
            let mut len = buf.len() as u32;
            let ok = QueryFullProcessImageNameW(
                proc_h,
                PROCESS_NAME_FORMAT(0),
                windows::core::PWSTR(buf.as_mut_ptr()),
                &mut len,
            )
            .is_ok();
            let _ = CloseHandle(proc_h);
            if ok {
                let win_exe = String::from_utf16_lossy(&buf[..len as usize]);
                let cur_exe = current_exe.to_string_lossy();
                if win_exe.eq_ignore_ascii_case(&cur_exe) {
                    return Some((hwnd, pid));
                }
            }
        }
    }
    None
}

#[cfg(windows)]
pub fn activate_existing_window() -> bool {
    use windows::Win32::UI::WindowsAndMessaging::{
        BringWindowToTop, SetForegroundWindow, ShowWindow, SW_RESTORE, SW_SHOW,
    };

    if let Some((hwnd, _)) = find_owned_settings_hwnd() {
        unsafe {
            let _ = ShowWindow(hwnd, SW_RESTORE);
            let _ = ShowWindow(hwnd, SW_SHOW);
            let _ = BringWindowToTop(hwnd);
            let _ = SetForegroundWindow(hwnd);
        }
        return true;
    }
    false
}

#[cfg(not(windows))]
pub fn activate_existing_window() -> bool {
    false
}

#[cfg(windows)]
pub fn is_system_dark_mode() -> bool {
    unsafe {
        use windows::Win32::System::Registry::{
            RegCloseKey, RegOpenKeyExW, RegQueryValueExW, HKEY, HKEY_CURRENT_USER, KEY_READ,
            REG_DWORD, REG_VALUE_TYPE,
        };
        use windows::core::w;

        let subkey = w!("Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize");
        let val_name = w!("AppsUseLightTheme");
        let mut hkey = HKEY::default();
        if RegOpenKeyExW(HKEY_CURRENT_USER, subkey, 0, KEY_READ, &mut hkey).is_ok() {
            let mut data: u32 = 0;
            let mut data_len = std::mem::size_of::<u32>() as u32;
            let mut val_type = REG_VALUE_TYPE::default();
            let res = RegQueryValueExW(
                hkey,
                val_name,
                None,
                Some(&mut val_type),
                Some(&mut data as *mut u32 as *mut u8),
                Some(&mut data_len),
            );
            let _ = RegCloseKey(hkey);
            if res.is_ok() && val_type == REG_DWORD {
                return data == 0; // 0 = dark mode, 1 = light mode
            }
        }
    }
    false
}

#[cfg(not(windows))]
pub fn is_system_dark_mode() -> bool {
    false
}

pub fn run_tauri(initial_tab: i32) {
    #[cfg(windows)]
    {
        if activate_existing_window() {
            return;
        }
    }

    INITIAL_TAB.store(initial_tab, Ordering::Relaxed);
    updater::cleanup_old_updates();

    tauri::Builder::default()
        .setup(|app| {
            use tauri::{Emitter, Manager};
            if let Some(window) = app.get_webview_window("main") {
                let icon_bytes = include_bytes!("../icons/icon.png");
                if let Ok(icon) = tauri::image::Image::from_bytes(icon_bytes) {
                    let _ = window.set_icon(icon);
                }

                #[cfg(windows)]
                {
                    use windows::Win32::Foundation::{HWND, WPARAM, LPARAM};
                    use windows::Win32::UI::WindowsAndMessaging::{
                        SendMessageW, WM_SETICON, ICON_BIG, ICON_SMALL, LoadImageW, IMAGE_ICON, LR_SHARED,
                    };
                    use windows::Win32::System::LibraryLoader::GetModuleHandleW;
                    use windows::core::PCWSTR;

                    if let Ok(hwnd_raw) = window.hwnd() {
                        let hwnd = HWND(hwnd_raw.0 as _);
                        unsafe {
                            if let Ok(hinst) = GetModuleHandleW(None) {
                                let icon_id = PCWSTR(1 as _);
                                if let Ok(hicon_big) = LoadImageW(hinst, icon_id, IMAGE_ICON, 32, 32, LR_SHARED) {
                                    let _ = SendMessageW(hwnd, WM_SETICON, WPARAM(ICON_BIG as _), LPARAM(hicon_big.0 as _));
                                }
                                if let Ok(hicon_sm) = LoadImageW(hinst, icon_id, IMAGE_ICON, 16, 16, LR_SHARED) {
                                    let _ = SendMessageW(hwnd, WM_SETICON, WPARAM(ICON_SMALL as _), LPARAM(hicon_sm.0 as _));
                                }
                            }
                        }
                    }
                }
            }

            // Watch settings.json mtime (metadata stat only unless modified) to push Tray/Pairing updates cleanly
            let watch_app = app.handle().clone();
            std::thread::spawn(move || {
                let store = store::SettingsStore::default();
                let settings_path = store::SettingsStore::default_path();
                let mut last_mtime = settings_path.metadata().and_then(|m| m.modified()).ok();
                let mut last_st = store.load();
                loop {
                    std::thread::sleep(std::time::Duration::from_millis(500));
                    let cur_mtime = settings_path.metadata().and_then(|m| m.modified()).ok();
                    if cur_mtime != last_mtime {
                        last_mtime = cur_mtime;
                        let st = store.load();
                        if st.service_enabled != last_st.service_enabled {
                            let _ = watch_app.emit(
                                "service-toggled",
                                serde_json::json!({ "enabled": st.service_enabled }),
                            );
                        }
                        if st.paired_devices != last_st.paired_devices {
                            let _ = watch_app.emit("paired-devices-changed", &st.paired_devices);
                        }
                        last_st = st;
                    }
                }
            });

            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            commands::get_settings,
            commands::save_settings,
            commands::toggle_service,
            commands::get_plugin_status,
            commands::install_plugin,
            commands::uninstall_plugin,
            commands::get_initial_tab,
            commands::get_system_theme,
            commands::check_for_updates,
            commands::open_release_url,
            commands::install_update_now,
            commands::get_active_conversion,
            commands::cancel_active_conversion,
            commands::pick_receive_folder,
            commands::start_mobile_pairing,
            commands::stop_mobile_pairing,
            commands::get_mobile_pairing_state,
            commands::get_mobile_presence,
            commands::unpair_mobile_device,
            commands::rename_mobile_device,
            commands::get_paired_devices,
            commands::start_mobile_download_server,
            commands::stop_mobile_download_server,
            commands::save_mobile_apk,
            commands::get_mobile_download_state,
            commands::consume_requested_tab,
        ])
        .run(tauri::generate_context!())
        .expect("error while running tauri application");
}

#[derive(Clone, Default)]
pub struct SettingsController;

impl SettingsController {
    pub fn new<F, T>(_on_save: F, _on_toggle_service: T) -> Self
    where
        F: Fn(AppSettings) + Send + Sync + 'static,
        T: Fn(bool) + Send + Sync + 'static,
    {
        Self
    }

    pub fn spawn<F, T>(on_save: F, on_toggle_service: T) -> Self
    where
        F: Fn(AppSettings) + Send + Sync + 'static,
        T: Fn(bool) + Send + Sync + 'static,
    {
        Self::new(on_save, on_toggle_service)
    }

    pub fn show(&self, settings: AppSettings) {
        self.show_tab(settings, -1);
    }

    pub fn show_tab(&self, _settings: AppSettings, tab: i32) {
        #[cfg(windows)]
        {
            if activate_existing_window() {
                if tab >= 0 {
                    let path = requested_tab_file();
                    let _ = fileuc_types::atomic_write_file(&path, tab.to_string().as_bytes());
                }
                return;
            }
        }

        let _ = std::fs::remove_file(requested_tab_file());
        if let Ok(exe) = std::env::current_exe() {
            let mut cmd = std::process::Command::new(exe);
            cmd.arg("--settings");
            if tab >= 0 {
                cmd.arg("--tab").arg(tab.to_string());
            }
            if let Ok(child) = cmd.spawn() {
                if let Ok(mut guard) = SETTINGS_PID.lock() {
                    *guard = Some(child.id());
                }
            }
        }
    }

    pub fn quit(&self) {
        let _ = std::fs::remove_file(requested_tab_file());
        #[cfg(windows)]
        {
            use windows::Win32::Foundation::{CloseHandle, LPARAM, WAIT_OBJECT_0, WPARAM};
            use windows::Win32::System::Threading::{
                OpenProcess, TerminateProcess, WaitForSingleObject, PROCESS_SYNCHRONIZE,
                PROCESS_TERMINATE,
            };
            use windows::Win32::UI::WindowsAndMessaging::{PostMessageW, WM_CLOSE};

            let found = find_owned_settings_hwnd();
            let tracked_pid = SETTINGS_PID.lock().ok().and_then(|mut g| g.take());
            let target_pid = found.map(|(_, p)| p).or(tracked_pid);

            if let Some((hwnd, _)) = found {
                unsafe {
                    let _ = PostMessageW(hwnd, WM_CLOSE, WPARAM(0), LPARAM(0));
                }
            }

            if let Some(pid) = target_pid {
                unsafe {
                    if let Ok(proc_h) = OpenProcess(PROCESS_SYNCHRONIZE | PROCESS_TERMINATE, false, pid) {
                        let wait = WaitForSingleObject(proc_h, 450);
                        if wait != WAIT_OBJECT_0 {
                            let _ = TerminateProcess(proc_h, 0);
                        }
                        let _ = CloseHandle(proc_h);
                    }
                }
            }
        }
    }
}

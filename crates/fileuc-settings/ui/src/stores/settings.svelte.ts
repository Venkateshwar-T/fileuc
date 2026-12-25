import { invoke } from '@tauri-apps/api/core';
import { listen } from '@tauri-apps/api/event';

export type Tab = 'home' | 'plugins' | 'mobile' | 'settings';
export type ThemeChoice = 'Dark' | 'Light' | 'System';
export type ModifierChoice = 'Ctrl' | 'Alt' | 'Shift';

export type UpdatePriority = 'standard' | 'blocking';

export interface PendingUpdate {
  version: string;
  release_url: string;
  release_name: string | null;
  download_url: string | null;
  priority?: UpdatePriority;
  release_notes?: string | null;
}

export interface UpdateCheckResponse {
  status: 'update_available' | 'up_to_date' | 'offline' | 'error';
  current_version: string;
  update: PendingUpdate | null;
  message: string | null;
}

export interface PairedDeviceRecord {
  device_id: string;
  device_name: string;
  token_hash_hex: string;
  paired_at_unix: number;
}

export interface MobilePairingUiState {
  active: boolean;
  qr_json: string;
  qr_svg_path: string;
  qr_size: number;
  pc_name: string;
  expires_in_secs: number;
  expires_at_unix?: number;
}

export interface MobileDownloadUiState {
  active: boolean;
  available: boolean;
  url: string;
  qr_svg_path: string;
  qr_size: number;
  apk_size_bytes: number;
  version: string;
  expires_at_unix?: number;
}

export interface AppSettings {
  trigger_modifier: string;
  qr_shortcut: string;
  search_shortcut: string;
  receive_shortcut: string;
  receive_folder: string | null;
  theme: ThemeChoice;
  accent_color: string;
  ffmpeg_path: string | null;
  auto_start: boolean;
  show_tray_icon: boolean;
  service_enabled: boolean;
  hud_style: string;
  output_mode: string;
  pending_update?: PendingUpdate | null;
  detailed_progress?: boolean;
  sync_device_id?: string;
  paired_devices?: PairedDeviceRecord[];
  mobile_sync_port?: number | null;
}

export interface PluginState {
  installed: boolean;
  downloading: boolean;
  progress: number;
  statusText: string;
  errorText: string | null;
}

export function createSettingsStore() {
  let activeTab = $state<Tab>('home');
  let isDarkMode = $state<boolean>(
    typeof document !== 'undefined' ? document.documentElement.classList.contains('dark') : false,
  );
  let listenersInitialized = false;

  let settingsError = $state<string | null>(null);

  let settings = $state<AppSettings>({
    trigger_modifier: 'Ctrl',
    qr_shortcut: 'Ctrl+Shift+Q',
    search_shortcut: 'Ctrl+Space',
    receive_shortcut: '',
    receive_folder: null,
    theme: 'System',
    accent_color: '#7066E0',
    ffmpeg_path: null,
    auto_start: true,
    show_tray_icon: true,
    service_enabled: true,
    hud_style: 'Donut',
    output_mode: 'NextToOriginal',
    detailed_progress: false,
    sync_device_id: '',
    paired_devices: [],
    mobile_sync_port: null,
  });

  async function pickReceiveFolder(): Promise<string | null> {
    try {
      const selected = await invoke<string | null>('pick_receive_folder');
      if (selected) {
        settings.receive_folder = selected;
        await saveSettings();
      }
      return selected;
    } catch {
      return null;
    }
  }

  async function startMobilePairing(): Promise<void> {
    await invoke('start_mobile_pairing');
  }

  async function stopMobilePairing(): Promise<void> {
    await invoke('stop_mobile_pairing');
  }

  async function getMobilePairingState(): Promise<MobilePairingUiState | null> {
    try {
      return await invoke<MobilePairingUiState>('get_mobile_pairing_state');
    } catch {
      return null;
    }
  }

  async function getMobilePresence(): Promise<string[]> {
    try {
      return await invoke<string[]>('get_mobile_presence');
    } catch {
      return [];
    }
  }

  async function unpairMobileDevice(deviceId: string): Promise<void> {
    await invoke('unpair_mobile_device', { deviceId });
    settings.paired_devices = (settings.paired_devices ?? []).filter((d) => d.device_id !== deviceId);
  }

  async function renameMobileDevice(deviceId: string, newName: string): Promise<void> {
    const trimmed = newName.trim();
    if (!trimmed) return;
    await invoke('rename_mobile_device', { deviceId, newName: trimmed });
    settings.paired_devices = (settings.paired_devices ?? []).map((d) =>
      d.device_id === deviceId ? { ...d, device_name: trimmed } : d
    );
  }

  async function refreshPairedDevices(): Promise<void> {
    try {
      const list = await invoke<PairedDeviceRecord[]>('get_paired_devices');
      settings.paired_devices = list;
    } catch {
      // Ignore transient read failures
    }
  }

  async function startMobileDownloadServer(): Promise<void> {
    await invoke('start_mobile_download_server');
  }

  async function stopMobileDownloadServer(): Promise<void> {
    try {
      await invoke('stop_mobile_download_server');
    } catch {
      // Ignore shutdown IPC failures
    }
  }

  async function saveMobileApk(): Promise<string | null> {
    return await invoke<string | null>('save_mobile_apk');
  }

  async function getMobileDownloadState(): Promise<MobileDownloadUiState | null> {
    try {
      return await invoke<MobileDownloadUiState>('get_mobile_download_state');
    } catch {
      return null;
    }
  }

  let ffmpeg = $state<PluginState>({
    installed: false,
    downloading: false,
    progress: 0,
    statusText: '',
    errorText: null,
  });

  let docx = $state<PluginState>({
    installed: false,
    downloading: false,
    progress: 0,
    statusText: '',
    errorText: null,
  });

  let uninstalledCount = $derived((ffmpeg.installed ? 0 : 1) + (docx.installed ? 0 : 1));

  const BLOCKING_CACHE_KEY = 'fileuc_blocking_update';
  let currentAppVersion = $state<string>('0.2.0');

  function readCachedBlockingUpdate(): PendingUpdate | null {
    try {
      const raw = localStorage.getItem(BLOCKING_CACHE_KEY);
      if (!raw) return null;
      const parsed = JSON.parse(raw) as PendingUpdate & { target_for_version?: string };
      if (
        parsed &&
        parsed.priority === 'blocking' &&
        parsed.target_for_version === currentAppVersion &&
        parsed.version !== currentAppVersion
      ) {
        return parsed;
      }
      localStorage.removeItem(BLOCKING_CACHE_KEY);
    } catch {}
    return null;
  }

  function syncBlockingCache(update: PendingUpdate | null) {
    try {
      if (update && update.priority === 'blocking') {
        localStorage.setItem(
          BLOCKING_CACHE_KEY,
          JSON.stringify({ ...update, target_for_version: currentAppVersion }),
        );
      } else {
        localStorage.removeItem(BLOCKING_CACHE_KEY);
      }
    } catch {}
  }

  const cachedBlocking = typeof localStorage !== 'undefined' ? readCachedBlockingUpdate() : null;
  let pendingUpdate = $state<PendingUpdate | null>(cachedBlocking);
  let isBlockingUpdate = $derived(pendingUpdate?.priority === 'blocking');
  let isInitialized = $state<boolean>(Boolean(cachedBlocking));
  let bannerDismissed = $state<boolean>(false);
  let isCheckingUpdate = $state<boolean>(false);
  let updateStatusMessage = $state<string>('');
  let isUpdating = $state<boolean>(false);
  let updateProgress = $state<number>(0);
  let updateProgressText = $state<string>('');
  let updateError = $state<string | null>(null);

  async function applyTheme(theme: ThemeChoice) {
    document.documentElement.classList.add('disable-transitions');

    if (theme === 'Light') {
      isDarkMode = false;
      document.documentElement.classList.remove('dark');
      document.documentElement.classList.add('light');
    } else if (theme === 'Dark') {
      isDarkMode = true;
      document.documentElement.classList.remove('light');
      document.documentElement.classList.add('dark');
    } else {
      let isDark = false;
      try {
        const sysTheme = await invoke<string>('get_system_theme');
        isDark = sysTheme === 'Dark';
      } catch {
        isDark = Boolean(window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches);
      }
      isDarkMode = isDark;
      if (isDark) {
        document.documentElement.classList.remove('light');
        document.documentElement.classList.add('dark');
      } else {
        document.documentElement.classList.remove('dark');
        document.documentElement.classList.add('light');
      }
    }

    // Persist resolved theme for synchronous frame-0 initialization on next launch
    try {
      localStorage.setItem('fileuc_theme_dark', isDarkMode ? '1' : '0');
    } catch {}

    // Force layout reflow so theme color variables update synchronously
    void document.documentElement.offsetHeight;
    requestAnimationFrame(() => {
      document.documentElement.classList.remove('disable-transitions');
    });
  }

  async function loadSettings() {
    try {
      const tabIdx = await invoke<number>('get_initial_tab');
      if (tabIdx === 1) activeTab = 'plugins';
      else if (tabIdx === 2) activeTab = 'settings';
    } catch {}

    try {
      const data = await invoke<AppSettings>('get_settings');
      if (data) {
        settings = data;
        await applyTheme(data.theme);
        if (data.pending_update) {
          pendingUpdate = data.pending_update;
          syncBlockingCache(data.pending_update);
          bannerDismissed = false;
        } else {
          pendingUpdate = null;
          syncBlockingCache(null);
        }
      }
    } catch {
      await applyTheme('System');
    } finally {
      isInitialized = true;
    }

    // Automatically check for updates on launch (with offline cache fallback)
    await checkForUpdates(false);
  }

  async function checkForUpdates(force = false) {
    if (isCheckingUpdate) return;
    isCheckingUpdate = true;
    updateStatusMessage = '';
    try {
      const res = await invoke<UpdateCheckResponse>('check_for_updates', { force });
      if (res) {
        currentAppVersion = res.current_version;
        if (res.status === 'update_available' && res.update) {
          pendingUpdate = res.update;
          syncBlockingCache(res.update);
          bannerDismissed = false; // Show banner if an update is detected
          updateStatusMessage = `v${res.update.version} available`;
        } else if (res.status === 'up_to_date') {
          pendingUpdate = null;
          syncBlockingCache(null);
          if (force) {
            updateStatusMessage = 'Up to date';
            setTimeout(() => {
              if (updateStatusMessage === 'Up to date') updateStatusMessage = '';
            }, 3500);
          }
        } else if (res.status === 'offline') {
          if (force) {
            updateStatusMessage = 'Offline';
            setTimeout(() => {
              if (updateStatusMessage === 'Offline') updateStatusMessage = '';
            }, 3500);
          }
        } else if (force) {
          updateStatusMessage = 'Check failed';
          setTimeout(() => {
            if (updateStatusMessage === 'Check failed') updateStatusMessage = '';
          }, 3500);
        }
      }
    } catch (e) {
      console.warn('Update check failed:', e);
      if (force) {
        updateStatusMessage = 'Offline';
        setTimeout(() => {
          if (updateStatusMessage === 'Offline') updateStatusMessage = '';
        }, 3500);
      }
    } finally {
      isCheckingUpdate = false;
    }
  }

  function dismissBanner() {
    if (isBlockingUpdate) return;
    bannerDismissed = true;
  }

  async function openReleaseUrl(url?: string) {
    const targetUrl = url || pendingUpdate?.download_url || pendingUpdate?.release_url;
    if (!targetUrl) return;
    try {
      await invoke('open_release_url', { url: targetUrl });
    } catch (e) {
      console.warn('Failed to open release URL:', e);
    }
  }

  async function startUpdate() {
    if (!pendingUpdate || !pendingUpdate.download_url) {
      await openReleaseUrl();
      return;
    }
    if (isUpdating) return;
    isUpdating = true;
    updateError = null;
    updateProgress = 0.05;
    updateProgressText = `Downloading v${pendingUpdate.version}...`;

    try {
      await invoke('install_update_now', { downloadUrl: pendingUpdate.download_url });
    } catch (e) {
      isUpdating = false;
      updateError = String(e);
    }
  }

  async function saveSettings(): Promise<boolean> {
    settingsError = null;
    try {
      const payload = $state.snapshot(settings);
      await invoke('save_settings', { newSettings: payload });
      return true;
    } catch (e) {
      settingsError = typeof e === 'string' ? e : String(e);
      console.warn('save_settings failed:', e);
      return false;
    }
  }

  async function toggleService(enabled: boolean): Promise<boolean> {
    const previous = settings.service_enabled;
    settingsError = null;
    settings.service_enabled = enabled;
    try {
      await invoke('toggle_service', { enabled });
      return true;
    } catch (e) {
      settings.service_enabled = previous;
      settingsError = typeof e === 'string' ? e : String(e);
      console.warn('toggle_service failed:', e);
      return false;
    }
  }

  async function loadPluginStatus() {
    try {
      const status = await invoke<{ ffmpeg_installed: boolean; docx_installed: boolean }>('get_plugin_status');
      ffmpeg.installed = status.ffmpeg_installed;
      docx.installed = status.docx_installed;
    } catch {
      // Mock fallback
    }
  }

  async function installPlugin(name: 'ffmpeg' | 'docx') {
    const target = name === 'ffmpeg' ? ffmpeg : docx;
    target.downloading = true;
    target.progress = 0;
    target.statusText = 'Starting...';
    target.errorText = null;

    try {
      await invoke('install_plugin', { name });
    } catch (e) {
      target.downloading = false;
      target.errorText = typeof e === 'string' ? e : String(e);
      target.statusText = '';
    }
  }

  async function uninstallPlugin(name: 'ffmpeg' | 'docx') {
    const target = name === 'ffmpeg' ? ffmpeg : docx;
    target.errorText = null;
    try {
      await invoke('uninstall_plugin', { name });
      target.installed = false;
      target.downloading = false;
      target.progress = 0;
      target.statusText = '';
    } catch (e) {
      target.errorText = typeof e === 'string' ? e : String(e);
      console.warn('uninstall failed:', e);
    }
  }

  // Setup real-time Tauri event listeners (guarded against duplicate attachment)
  async function initListeners() {
    if (listenersInitialized) return;
    listenersInitialized = true;

    try {
      await listen<{ name: string; progress: number; text: string; done: boolean; error?: string }>('plugin-progress', (event) => {
        const payload = event.payload;
        const target = payload.name === 'ffmpeg' ? ffmpeg : docx;
        target.progress = payload.progress;
        target.statusText = payload.text;

        if (payload.done) {
          target.downloading = false;
          if (!payload.error) {
            target.installed = true;
            target.progress = 1.0;
            target.errorText = null;
          } else {
            target.errorText = payload.error;
          }
        }
      });

      await listen<{ enabled: boolean }>('service-toggled', (event) => {
        settings.service_enabled = event.payload.enabled;
      });

      await listen<{ paired_devices: PairedDeviceRecord[] }>('paired-devices-changed', (event) => {
        settings.paired_devices = event.payload.paired_devices ?? [];
      });

      await listen<{ progress: number; text: string; done: boolean; error?: string }>('update-progress', (event) => {
        const payload = event.payload;
        updateProgress = payload.progress;
        updateProgressText = payload.text;
        if (payload.error) {
          updateError = payload.error;
          isUpdating = false;
        } else if (payload.done) {
          updateProgress = 1.0;
        }
      });
    } catch {
      // Not in Tauri context (browser preview)
    }
  }

  return {
    get activeTab() { return activeTab; },
    set activeTab(val: Tab) { activeTab = val; },
    get isDarkMode() { return isDarkMode; },
    get settings() { return settings; },
    get settingsError() { return settingsError; },
    get ffmpeg() { return ffmpeg; },
    get docx() { return docx; },
    get uninstalledCount() { return uninstalledCount; },
    get pendingUpdate() { return pendingUpdate; },
    get isBlockingUpdate() { return isBlockingUpdate; },
    get isInitialized() { return isInitialized; },
    get bannerDismissed() { return bannerDismissed; },
    get isCheckingUpdate() { return isCheckingUpdate; },
    get updateStatusMessage() { return updateStatusMessage; },
    get currentAppVersion() { return currentAppVersion; },
    get isUpdating() { return isUpdating; },
    get updateProgress() { return updateProgress; },
    get updateProgressText() { return updateProgressText; },
    get updateError() { return updateError; },
    loadSettings,
    saveSettings,
    toggleService,
    loadPluginStatus,
    installPlugin,
    uninstallPlugin,
    initListeners,
    applyTheme,
    checkForUpdates,
    dismissBanner,
    openReleaseUrl,
    startUpdate,
    pickReceiveFolder,
    startMobilePairing,
    stopMobilePairing,
    getMobilePairingState,
    getMobilePresence,
    unpairMobileDevice,
    renameMobileDevice,
    refreshPairedDevices,
    startMobileDownloadServer,
    stopMobileDownloadServer,
    saveMobileApk,
    getMobileDownloadState,
  };
}

export const store = createSettingsStore();

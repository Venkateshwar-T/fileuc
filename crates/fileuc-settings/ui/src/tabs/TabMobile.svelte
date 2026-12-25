<script lang="ts">
  import { onDestroy, onMount } from 'svelte';
  import {
    store,
    type MobileDownloadUiState,
    type MobilePairingUiState,
  } from '../stores/settings.svelte';
  import Card from '../components/Card.svelte';
  import { Check, Download, Maximize2, Pencil, Smartphone, Trash2, X } from 'lucide-svelte';

  const MAX_PAIRED_DEVICES = 2;

  // --- Android Companion APK Download State ---
  let mobileDownload = $state<MobileDownloadUiState | null>(null);
  let mobileDownloadError = $state<string | null>(null);
  let downloadPollTimer: ReturnType<typeof setInterval> | null = null;
  let savingApk = $state(false);
  let apkSavedPath = $state<string | null>(null);
  let apkSaveError = $state<string | null>(null);

  // --- Mobile Sync & Pairing State ---
  let pairingState = $state<MobilePairingUiState | null>(null);
  let pairingRequested = $state(false);
  let pairingError = $state<string | null>(null);
  let pairingRemainingSecs = $state(0);
  let qrExpanded = $state(false);
  let onlineDeviceIds = $state<string[]>([]);
  let deviceActionError = $state<string | null>(null);
  let editingDeviceId = $state<string | null>(null);
  let renameDraft = $state('');
  let pairingPollTimer: ReturnType<typeof setInterval> | null = null;
  let pairingCountdownTimer: ReturnType<typeof setInterval> | null = null;
  let devicePollTimer: ReturnType<typeof setInterval> | null = null;

  const isAtPairingLimit = $derived((store.settings.paired_devices ?? []).length >= MAX_PAIRED_DEVICES);

  function formatApkSize(bytes: number): string {
    if (!bytes || bytes <= 0) return '';
    return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
  }

  function stopDownloadPolling() {
    if (downloadPollTimer) {
      clearInterval(downloadPollTimer);
      downloadPollTimer = null;
    }
  }

  async function initDownloadPortal() {
    mobileDownloadError = null;
    try {
      await store.startMobileDownloadServer();
    } catch (e) {
      mobileDownloadError =
        typeof e === 'string' ? e : 'Start the FileUC background app to enable phone download.';
      return;
    }

    const checkState = async () => {
      const next = await store.getMobileDownloadState();
      if (next) {
        mobileDownload = next;
        if (!next.available && !next.active) {
          mobileDownloadError = 'Android app installer is not bundled in this build.';
          return true;
        }
        if (next.active && next.qr_svg_path) {
          return true;
        }
      }
      return false;
    };

    if (await checkState()) return;
    let attempts = 0;
    downloadPollTimer = setInterval(async () => {
      attempts += 1;
      if ((await checkState()) || attempts >= 25) {
        stopDownloadPolling();
        if (!mobileDownload?.active && !mobileDownloadError) {
          mobileDownloadError = 'Timed out preparing local download portal.';
        }
      }
    }, 300);
  }

  async function handleSaveApkToPc() {
    if (savingApk) return;
    savingApk = true;
    apkSaveError = null;
    apkSavedPath = null;
    try {
      const saved = await store.saveMobileApk();
      if (saved) {
        apkSavedPath = saved;
      }
    } catch (e) {
      apkSaveError = typeof e === 'string' ? e : 'Failed to save APK file.';
    } finally {
      savingApk = false;
    }
  }

  function computeRemainingSecs(state: MobilePairingUiState | null): number {
    if (!state?.active) return 0;
    if (state.expires_at_unix && state.expires_at_unix > 0) {
      return Math.max(0, state.expires_at_unix - Math.floor(Date.now() / 1000));
    }
    return Math.max(0, state.expires_in_secs ?? 0);
  }

  function startCountdown() {
    stopCountdown();
    pairingRemainingSecs = computeRemainingSecs(pairingState);
    pairingCountdownTimer = setInterval(() => {
      if (!pairingState?.active) {
        stopCountdown();
        return;
      }
      const next = pairingState.expires_at_unix
        ? computeRemainingSecs(pairingState)
        : Math.max(0, pairingRemainingSecs - 1);
      pairingRemainingSecs = next;
      if (next <= 0) {
        handleStopPairing();
      }
    }, 1000);
  }

  function stopCountdown() {
    if (pairingCountdownTimer) {
      clearInterval(pairingCountdownTimer);
      pairingCountdownTimer = null;
    }
  }

  async function pollPairing() {
    const state = await store.getMobilePairingState();
    const wasActive = pairingState?.active ?? false;
    pairingState = state;
    if (state?.active) {
      pairingRequested = false;
      pairingError = null;
      pairingRemainingSecs = computeRemainingSecs(state);
      if (pairingRemainingSecs <= 0) {
        await handleStopPairing();
        return;
      }
      if (!pairingCountdownTimer) startCountdown();
    } else if (wasActive && !state?.active) {
      qrExpanded = false;
      stopCountdown();
      stopPairingPolling();
      await refreshPairedDevices();
    }
  }

  function startPairingPolling() {
    stopPairingPolling();
    pairingPollTimer = setInterval(pollPairing, 500);
  }

  function stopPairingPolling() {
    if (pairingPollTimer) {
      clearInterval(pairingPollTimer);
      pairingPollTimer = null;
    }
  }

  async function handleStartPairing() {
    if (isAtPairingLimit) return;
    pairingError = null;
    pairingRequested = true;
    qrExpanded = false;
    try {
      await store.startMobilePairing();
      await pollPairing();
      startPairingPolling();
    } catch (e) {
      pairingRequested = false;
      pairingError = typeof e === 'string' ? e : 'Maximum 2 devices can be paired.';
    }
  }

  async function handleStopPairing() {
    pairingRequested = false;
    pairingError = null;
    qrExpanded = false;
    pairingRemainingSecs = 0;
    stopCountdown();
    stopPairingPolling();
    await store.stopMobilePairing();
    pairingState = null;
  }

  async function refreshPairedDevices() {
    if (document.hidden) return;
    if (!editingDeviceId) {
      await store.refreshPairedDevices();
    }
    onlineDeviceIds = await store.getMobilePresence();
  }

  function startRename(deviceId: string, currentName: string) {
    deviceActionError = null;
    editingDeviceId = deviceId;
    renameDraft = currentName;
  }

  function cancelRename() {
    editingDeviceId = null;
    renameDraft = '';
  }

  async function saveRename(deviceId: string) {
    const trimmed = renameDraft.trim();
    if (trimmed) {
      deviceActionError = null;
      try {
        await store.renameMobileDevice(deviceId, trimmed);
      } catch (e) {
        deviceActionError = typeof e === 'string' ? e : 'Failed to rename device.';
      }
    }
    cancelRename();
  }

  async function handleUnpair(deviceId: string) {
    deviceActionError = null;
    try {
      await store.unpairMobileDevice(deviceId);
    } catch (e) {
      deviceActionError = typeof e === 'string' ? e : 'Failed to unpair device.';
    }
  }

  function handleTabVisibilityChange() {
    if (!document.hidden) {
      void refreshPairedDevices();
    }
  }

  onMount(async () => {
    void initDownloadPortal();

    const existing = await store.getMobilePairingState();
    if (existing?.active) {
      pairingState = existing;
      pairingRemainingSecs = computeRemainingSecs(existing);
      startCountdown();
      startPairingPolling();
    }
    await refreshPairedDevices();
    devicePollTimer = setInterval(refreshPairedDevices, 1500);
    document.addEventListener('visibilitychange', handleTabVisibilityChange);
  });

  onDestroy(() => {
    document.removeEventListener('visibilitychange', handleTabVisibilityChange);
    stopDownloadPolling();
    void store.stopMobileDownloadServer();
    stopCountdown();
    stopPairingPolling();
    if (devicePollTimer) {
      clearInterval(devicePollTimer);
      devicePollTimer = null;
    }
  });
</script>

<div class="space-y-6">
  <!-- Header Title -->
  <div>
    <h1 class="text-xl font-bold tracking-tight text-gray-100 font-display">Mobile App</h1>
    <p class="text-xs text-gray-400 mt-1">
      Install the FileUC Android app and manage your paired phones
    </p>
  </div>

  <!-- Section 1: Install Android App -->
  <div>
    <div class="text-[11px] font-semibold uppercase tracking-wider text-gray-400 mb-2.5">
      Install Companion App
    </div>

    <Card class="space-y-4">
      <div class="flex items-start justify-between gap-4">
        <div class="flex items-start gap-3 min-w-0">
          <div
            class="p-2 rounded-lg shrink-0 text-accent"
            style="background-color: rgba(112, 102, 224, 0.14);"
          >
            <Smartphone size={16} />
          </div>
          <div class="min-w-0">
            <div class="text-sm font-semibold text-gray-100">FileUC for Android</div>
            <div class="text-xs text-gray-400 mt-0.5 leading-normal">
              Scan the QR code on the same Wi-Fi, or save the APK file to this PC and send it to your phone.
              {#if mobileDownload?.version}
                <span class="text-gray-300 font-medium">
                  v{mobileDownload.version}{#if mobileDownload.apk_size_bytes} · {formatApkSize(mobileDownload.apk_size_bytes)}{/if}
                </span>
              {/if}
            </div>
          </div>
        </div>

        <button
          type="button"
          onclick={handleSaveApkToPc}
          disabled={savingApk || (mobileDownload !== null && !mobileDownload.available)}
          class="inline-flex items-center gap-1.5 px-3 py-1.5 text-xs font-semibold text-white bg-accent hover:bg-accent-hover rounded-md shadow-sm transition-all duration-150 shrink-0 disabled:opacity-50 disabled:cursor-not-allowed cursor-pointer"
        >
          <Download size={13} class="shrink-0" />
          <span>{savingApk ? 'Saving...' : 'Save APK'}</span>
        </button>
      </div>

      {#if apkSavedPath}
        <div class="flex items-center gap-2 text-xs text-emerald-400">
          <Check size={14} class="shrink-0" />
          <span class="truncate" title={apkSavedPath}>Saved to {apkSavedPath}</span>
        </div>
      {:else if apkSaveError}
        <div class="text-xs text-red-400">{apkSaveError}</div>
      {/if}

      <div class="h-px bg-dark-border w-full"></div>

      {#if mobileDownloadError}
        <div class="py-2 text-xs text-amber-400">
          {mobileDownloadError}
        </div>
      {:else if mobileDownload?.active && mobileDownload?.qr_svg_path}
        <div class="flex items-center gap-5">
          <div class="p-2.5 bg-white rounded-lg shrink-0 shadow-sm">
            <svg
              viewBox="0 0 {mobileDownload.qr_size} {mobileDownload.qr_size}"
              class="w-36 h-36 text-gray-900"
              shape-rendering="crispEdges"
            >
              <path d={mobileDownload.qr_svg_path} fill="currentColor" />
            </svg>
          </div>
          <div class="space-y-1.5 min-w-0 flex-1">
            <div class="text-sm font-semibold text-gray-100">Scan to Install Over Wi-Fi</div>
            <div class="text-xs text-gray-400 leading-relaxed">
              Connect your phone to the same Wi-Fi as this PC, then scan this QR code with your phone's camera to open the installer page.
            </div>
            <div class="text-[11px] text-gray-400 pt-1">
              Prefer manual transfer? Use <span class="text-gray-200 font-medium">Save APK</span> above to save the installer anywhere on your PC.
            </div>
          </div>
        </div>
      {:else}
        <div class="flex items-center gap-5">
          <div class="w-36 h-36 rounded-lg bg-dark-control border border-dark-border flex items-center justify-center text-xs text-gray-400 shrink-0 text-center px-3">
            Preparing QR code...
          </div>
          <div class="space-y-1.5 min-w-0 flex-1">
            <div class="text-sm font-semibold text-gray-100">Scan to Install Over Wi-Fi</div>
            <div class="text-xs text-gray-400 leading-relaxed">
              Starting the local Wi-Fi download portal...
            </div>
          </div>
        </div>
      {/if}
    </Card>
  </div>

  <!-- Section 2: Mobile Sync & Paired Devices -->
  <div>
    <div class="text-[11px] font-semibold uppercase tracking-wider text-gray-400 mb-2.5">
      Mobile Sync &amp; Paired Devices
    </div>

    <Card class="space-y-4">
      <div class="flex items-center justify-between gap-4">
        <div>
          <div class="text-sm font-semibold text-gray-100">Android Companion Pairing</div>
          <div class="text-xs text-gray-400 mt-0.5 leading-normal">
            Pair up to 2 phones over Wi-Fi for instant targeted sends, Share Sheet uploads, and clipboard sync
          </div>
        </div>

        {#if pairingState?.active || pairingRequested}
          <button
            type="button"
            onclick={handleStopPairing}
            class="px-3 py-1.5 text-xs font-medium text-gray-300 hover:text-white bg-dark-card hover:bg-dark-control border border-dark-border rounded-md transition-colors cursor-pointer shrink-0"
          >
            Cancel
          </button>
        {:else}
          <button
            type="button"
            onclick={handleStartPairing}
            disabled={isAtPairingLimit}
            class="px-3 py-1.5 text-xs font-semibold text-white bg-accent hover:bg-accent-hover rounded-md shadow-sm transition-all duration-150 shrink-0 disabled:opacity-50 disabled:cursor-not-allowed cursor-pointer"
          >
            Pair Phone
          </button>
        {/if}
      </div>

      {#if isAtPairingLimit}
        <div class="text-xs text-amber-400/90">
          Maximum 2 phones paired — unpair an existing device below before adding another.
        </div>
      {:else if pairingError}
        <div class="text-xs text-red-400">
          {pairingError}
        </div>
      {/if}

      {#if pairingState?.active && pairingState.qr_svg_path}
        <div class="p-4 bg-dark-card border border-dark-border rounded-lg flex items-center gap-5">
          <button
            type="button"
            onclick={() => (qrExpanded = true)}
            title="Expand QR code"
            class="group relative p-2.5 bg-white rounded-lg shrink-0 cursor-pointer focus:outline-none focus:ring-2 focus:ring-accent"
          >
            <svg
              viewBox="0 0 {pairingState.qr_size} {pairingState.qr_size}"
              class="w-36 h-36 text-gray-900"
              shape-rendering="crispEdges"
            >
              <path d={pairingState.qr_svg_path} fill="currentColor" />
            </svg>
            <span class="pointer-events-none absolute inset-0 rounded-lg bg-black/45 opacity-0 group-hover:opacity-100 transition-opacity duration-150 flex items-center justify-center">
              <span class="p-2.5 rounded-full bg-dark-card/90 text-white border border-white/15 shadow-lg">
                <Maximize2 size={16} />
              </span>
            </span>
          </button>
          <div class="space-y-1.5 min-w-0">
            <div class="text-sm font-semibold text-gray-100">
              Scan with FileUC Mobile
            </div>
            <div class="text-xs text-gray-400 leading-relaxed">
              Open <span class="text-gray-200 font-medium">FileUC</span> on Android and tap
              <span class="text-gray-200 font-medium">Pair PC</span> to connect securely over Wi-Fi.
            </div>
            <div class="text-[11px] font-medium text-accent pt-1">
              Expires in {pairingRemainingSecs}s · {pairingState.pc_name}
            </div>
          </div>
        </div>
      {:else if pairingRequested}
        <div class="p-3 bg-dark-card border border-dark-border rounded-lg text-xs text-gray-400">
          Preparing pairing QR code...
        </div>
      {/if}

      <div class="h-px bg-dark-border w-full"></div>

      {#if deviceActionError}
        <div class="text-xs text-red-400">
          {deviceActionError}
        </div>
      {/if}

      {#if (store.settings.paired_devices ?? []).length === 0}
        <div class="text-xs text-gray-400 py-1">
          No phones paired yet. Click <span class="text-gray-200 font-medium">Pair Phone</span> above to get started.
        </div>
      {:else}
        <div class="space-y-2">
          <div class="text-xs font-semibold text-gray-300">
            Paired Devices ({store.settings.paired_devices.length}/{MAX_PAIRED_DEVICES})
          </div>
          {#each store.settings.paired_devices as dev (dev.device_id)}
            {@const isOnline = onlineDeviceIds.includes(dev.device_id)}
            <div class="flex items-center justify-between gap-3 px-3 py-2.5 bg-dark-card border border-dark-border rounded-md">
              <div class="min-w-0 flex-1">
                {#if editingDeviceId === dev.device_id}
                  <div class="flex items-center gap-1.5">
                    <input
                      type="text"
                      bind:value={renameDraft}
                      maxlength={40}
                      onkeydown={(e) => {
                        if (e.key === 'Enter') saveRename(dev.device_id);
                        if (e.key === 'Escape') cancelRename();
                      }}
                      class="w-full max-w-[200px] px-2 py-1 text-xs text-gray-100 bg-dark-control border border-dark-border rounded focus:outline-none focus:border-accent"
                      placeholder="Device name"
                    />
                    <button
                      type="button"
                      onclick={() => saveRename(dev.device_id)}
                      title="Save name"
                      class="p-1 text-emerald-400 hover:text-emerald-300 hover:bg-dark-control rounded cursor-pointer"
                    >
                      <Check size={13} />
                    </button>
                    <button
                      type="button"
                      onclick={cancelRename}
                      title="Cancel"
                      class="p-1 text-gray-400 hover:text-gray-200 hover:bg-dark-control rounded cursor-pointer"
                    >
                      <X size={13} />
                    </button>
                  </div>
                {:else}
                  <div class="flex items-center gap-2 min-w-0">
                    <span
                      class="h-2 w-2 rounded-full shrink-0"
                      class:bg-emerald-400={isOnline}
                      class:bg-gray-500={!isOnline}
                      title={isOnline ? 'Connected on Wi-Fi' : 'Offline'}
                    ></span>
                    <span class="text-xs font-semibold text-gray-100 truncate">
                      {dev.device_name}
                    </span>
                    <span class="text-[11px] shrink-0 {isOnline ? 'text-emerald-400' : 'text-gray-500'}">
                      {isOnline ? 'Connected' : 'Offline'}
                    </span>
                  </div>
                {/if}
              </div>
              <div class="flex items-center gap-2 shrink-0">
                {#if editingDeviceId !== dev.device_id}
                  <button
                    type="button"
                    onclick={() => startRename(dev.device_id, dev.device_name)}
                    title="Rename device"
                    class="inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium text-gray-300 hover:text-white bg-dark-control hover:bg-dark-border/60 border border-dark-border rounded-lg transition-all duration-150 cursor-pointer"
                  >
                    <Pencil size={12} class="shrink-0" />
                    <span>Rename</span>
                  </button>
                {/if}
                <button
                  type="button"
                  onclick={() => handleUnpair(dev.device_id)}
                  class="inline-flex items-center gap-1.5 px-3 py-1.5 text-xs font-medium rounded-lg border border-red-500/30 bg-red-500/10 hover:bg-red-600 hover:border-red-600 text-red-400 hover:text-white transition-all duration-150 cursor-pointer shadow-sm active:scale-[0.98]"
                >
                  <Trash2 size={13} class="shrink-0" />
                  <span>Unpair</span>
                </button>
              </div>
            </div>
          {/each}
        </div>
      {/if}
    </Card>
  </div>
</div>

{#if qrExpanded && pairingState?.active && pairingState.qr_svg_path}
  <div
    role="dialog"
    aria-modal="true"
    aria-label="Expanded Pairing QR Code"
    tabindex="-1"
    onclick={(e) => {
      if (e.target === e.currentTarget) qrExpanded = false;
    }}
    onkeydown={(e) => {
      if (e.key === 'Escape') qrExpanded = false;
    }}
    style="margin-top: 0;"
    class="fixed inset-0 z-50 !m-0 bg-black/75 backdrop-blur-sm flex items-center justify-center p-6"
  >
    <div class="relative w-full max-w-sm p-6 bg-dark-card border border-dark-border rounded-2xl flex flex-col items-center text-center gap-4">
      <button
        type="button"
        onclick={() => (qrExpanded = false)}
        title="Close"
        class="absolute top-3.5 right-3.5 p-1.5 text-gray-400 hover:text-white hover:bg-dark-control rounded-lg transition-colors cursor-pointer"
      >
        <X size={16} />
      </button>
      <div class="text-sm font-semibold text-gray-100">Scan with FileUC Mobile</div>
      <div class="p-4 bg-white rounded-xl">
        <svg
          viewBox="0 0 {pairingState.qr_size} {pairingState.qr_size}"
          class="w-64 h-64 text-gray-900"
          shape-rendering="crispEdges"
        >
          <path d={pairingState.qr_svg_path} fill="currentColor" />
        </svg>
      </div>
      <div class="text-xs text-gray-400">
        Open <span class="text-gray-200 font-medium">FileUC</span> on Android and tap
        <span class="text-gray-200 font-medium">Pair PC</span>
      </div>
      <div class="text-xs font-medium text-accent">
        Expires in {pairingRemainingSecs}s · {pairingState.pc_name}
      </div>
    </div>
  </div>
{/if}

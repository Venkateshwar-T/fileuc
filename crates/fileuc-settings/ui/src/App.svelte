<script lang="ts">
  import { onMount, onDestroy } from 'svelte';
  import { invoke } from '@tauri-apps/api/core';
  import { store } from './stores/settings.svelte';
  import { UPDATE_CONFIG } from './config/updateConfig';
  import Sidebar from './components/Sidebar.svelte';
  import UpdateBanner from './components/UpdateBanner.svelte';
  import ActiveConversionBar, { type ActiveConversionInfo } from './components/ActiveConversionBar.svelte';
  import TabHome from './tabs/TabHome.svelte';
  import TabPlugins from './tabs/TabPlugins.svelte';
  import TabMobile from './tabs/TabMobile.svelte';
  import TabSettings from './tabs/TabSettings.svelte';

  let activeConversion = $state<ActiveConversionInfo | null>(null);
  let pollTimer: ReturnType<typeof setTimeout> | null = null;
  let isDestroyed = false;

  let hideAppShellForBlocker = $derived(
    store.isBlockingUpdate && UPDATE_CONFIG.blockingUiStyle === 'fullpage',
  );

  async function checkRequestedTab() {
    try {
      const reqTab = await invoke<number | null>('consume_requested_tab');
      if (reqTab === 0) store.activeTab = 'home';
      else if (reqTab === 1) store.activeTab = 'plugins';
      else if (reqTab === 2) store.activeTab = 'settings';
      else if (reqTab === 3) store.activeTab = 'mobile';
    } catch {}
  }

  function clearPollTimer() {
    if (pollTimer) {
      clearTimeout(pollTimer);
      pollTimer = null;
    }
  }

  async function pollStep() {
    if (isDestroyed || document.hidden) return;
    await checkRequestedTab();
    let isActive = false;
    try {
      const info = await invoke<ActiveConversionInfo | null>('get_active_conversion');
      if (info && info.is_active) {
        activeConversion = info;
        isActive = true;
      } else {
        activeConversion = null;
      }
    } catch {
      activeConversion = null;
    }
    if (!isDestroyed && !document.hidden) {
      pollTimer = setTimeout(pollStep, isActive ? 150 : 750);
    }
  }

  function handleVisibilityChange() {
    if (document.hidden) {
      clearPollTimer();
    } else if (!isDestroyed) {
      clearPollTimer();
      void pollStep();
    }
  }

  onMount(async () => {
    await store.loadSettings();
    await store.loadPluginStatus();
    await store.initListeners();
    window.addEventListener('focus', checkRequestedTab);
    document.addEventListener('visibilitychange', handleVisibilityChange);
    void pollStep();
  });

  onDestroy(() => {
    isDestroyed = true;
    window.removeEventListener('focus', checkRequestedTab);
    document.removeEventListener('visibilitychange', handleVisibilityChange);
    clearPollTimer();
  });
</script>

<div class="flex h-screen w-screen overflow-hidden bg-dark-bg text-gray-200 antialiased select-none font-sans">
  {#if !store.isInitialized}
    <!-- Empty themed frame while persisted settings resolve (~10ms) to prevent UI flash -->
  {:else if hideAppShellForBlocker}
    <UpdateBanner />
  {:else}
    <!-- Left Fixed Sidebar -->
    <Sidebar />

    <!-- Main Scrollable Content Area -->
    <main class="flex-1 h-full overflow-y-auto px-6 py-6">
      <div class="max-w-2xl mx-auto pb-6 space-y-6">
        <UpdateBanner />

        {#if store.activeTab === 'home'}
          <TabHome />
        {:else if store.activeTab === 'plugins'}
          <TabPlugins />
        {:else if store.activeTab === 'mobile'}
          <TabMobile />
        {:else if store.activeTab === 'settings'}
          <TabSettings />
        {/if}

        {#if activeConversion && activeConversion.is_active}
          <ActiveConversionBar info={activeConversion} />
        {/if}
      </div>
    </main>
  {/if}
</div>

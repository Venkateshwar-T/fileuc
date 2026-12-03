<script lang="ts">
  import { store, type PluginState } from '../stores/settings.svelte';
  import Card from '../components/Card.svelte';
  import { Loader2, Trash2, Download } from 'lucide-svelte';
</script>

{#snippet pluginCard(id: 'ffmpeg' | 'docx', title: string, description: string, plugin: PluginState)}
  <Card class="space-y-3.5">
    <div>
      <h3 class="text-sm font-semibold text-gray-100">{title}</h3>
      <p class="text-xs text-gray-400 mt-1 leading-normal">{description}</p>
    </div>

    {#if plugin.downloading}
      <div class="flex items-center justify-between gap-4">
        <div class="flex items-center gap-2 text-xs text-accent font-medium min-w-0">
          <Loader2 size={14} class="animate-spin shrink-0" />
          <span class="truncate">{plugin.statusText || 'Installing...'}</span>
        </div>

        <div class="flex items-center gap-3 shrink-0">
          <div class="w-32 h-1.5 rounded-full bg-dark-control overflow-hidden border border-dark-border">
            <div
              class="h-full bg-accent transition-all duration-200"
              style="width: {Math.round(plugin.progress * 100)}%"
            ></div>
          </div>
          <span class="text-xs font-mono text-accent">{Math.round(plugin.progress * 100)}%</span>
        </div>
      </div>
    {:else}
      <div class="flex items-center justify-between">
        <div class="text-xs font-medium">
          {#if plugin.installed}
            <span class="text-green-500 font-medium">Installed</span>
          {:else}
            <span class="text-red-500 font-medium">Not installed</span>
          {/if}
        </div>

        <div>
          {#if plugin.installed}
            <button
              type="button"
              onclick={() => store.uninstallPlugin(id)}
              class="inline-flex items-center gap-1.5 px-3 py-1.5 text-xs font-medium rounded-lg border border-red-500/30 bg-red-500/10 hover:bg-red-600 hover:border-red-600 text-red-400 hover:text-white transition-all duration-150 cursor-pointer shadow-sm active:scale-[0.98]"
            >
              <Trash2 size={13} class="shrink-0" />
              <span>Uninstall</span>
            </button>
          {:else}
            <button
              type="button"
              onclick={() => store.installPlugin(id)}
              class="inline-flex items-center gap-1.5 px-3.5 py-1.5 text-xs font-medium text-white rounded-lg shadow-sm bg-accent hover:bg-accent-hover transition-all duration-150 cursor-pointer active:scale-[0.98]"
            >
              <Download size={13} class="shrink-0" />
              <span>Install</span>
            </button>
          {/if}
        </div>
      </div>
    {/if}

    {#if plugin.errorText && !plugin.downloading}
      <div class="flex items-start justify-between gap-2 text-xs text-red-400 bg-red-500/10 border border-red-500/25 rounded-lg px-3 py-2">
        <span class="break-words">{plugin.errorText}</span>
        <button
          type="button"
          onclick={() => (plugin.errorText = null)}
          class="text-red-300 hover:text-white shrink-0 font-medium cursor-pointer"
        >
          Dismiss
        </button>
      </div>
    {/if}
  </Card>
{/snippet}

<div class="space-y-6">
  <!-- Header Title -->
  <div>
    <h1 class="text-xl font-bold tracking-tight text-gray-100 font-display">Plugins &amp; Engines</h1>
    <p class="text-xs text-gray-400 mt-1">
      Optional offline processing engines for specialized media and document conversions
    </p>
  </div>

  <!-- Plugins List -->
  <div>
    <div class="text-[11px] font-semibold uppercase tracking-wider text-gray-400 mb-2.5">
      Offline Engines
    </div>

    <div class="space-y-3">
      {@render pluginCard(
        'ffmpeg',
        'FFmpeg Media Engine',
        'Required for converting and optimizing audio/video files (MP4, MP3, GIF, WebM, WAV).',
        store.ffmpeg,
      )}
      {@render pluginCard(
        'docx',
        'Office & Document Intelligence Engine',
        'Enables high-fidelity PDF conversion to Word (DOCX), Excel (XLSX), preserved table structures, and offline OCR text recognition.',
        store.docx,
      )}
    </div>
  </div>
</div>

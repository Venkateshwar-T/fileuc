import './app.css';
import { mount } from 'svelte';
import App from './App.svelte';

// Disable native WebView2 browser context menu (Refresh, Save as, Print, etc.)
// and browser reload/print/save shortcuts while keeping normal text editing intact.
window.addEventListener(
  'contextmenu',
  (e) => {
    e.preventDefault();
  },
  { capture: true },
);

window.addEventListener(
  'keydown',
  (e) => {
    const key = e.key.toLowerCase();
    const ctrlOrMeta = e.ctrlKey || e.metaKey;
    if (
      key === 'f5' ||
      (ctrlOrMeta && (key === 'r' || key === 'p' || key === 's'))
    ) {
      e.preventDefault();
    }
  },
  { capture: true },
);

const app = mount(App, {
  target: document.getElementById('app')!,
});

export default app;

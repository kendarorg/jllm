import {onMounted, onUnmounted, ref} from '../vendor/vue.esm-browser.prod.js';
import {openBridge, themeOf} from '../pluginBridge.js';

/**
 * The page of a plugin, in a frame that has no access to the session, the storage or the API of this application: it asks
 * through the bridge, which reaches the API of that plugin only.
 */
export default {
  props: {page: {type: Object, required: true}},     // {id, label, url}
  setup(props) {
    const left = ref(false);       // the frame went to another document: it is served no more
    const attempt = ref(0);
    let bridge = null, loaded = false;

    const theme = () => themeOf(getComputedStyle(document.body).backgroundColor);
    let shown = theme();
    const onTheme = () => {
      const now = theme();
      if (now === shown) return;
      shown = now;
      if (loaded && bridge) bridge.sendTheme();
    };
    const observer = new MutationObserver(onTheme);
    const scheme = window.matchMedia('(prefers-color-scheme: light)');

    const stop = () => { if (bridge) bridge.stop(); bridge = null; };
    // before the page runs: its first request must find the listener
    const open = el => {
      if (!el || bridge || left.value) return;
      loaded = false;
      bridge = openBridge({id: props.page.id, frame: el, win: window, theme});
    };
    function onLoad() {
      if (!bridge) return;
      if (loaded) { stop(); left.value = true; return; }
      loaded = true;
      bridge.start();
    }
    const reopen = () => { stop(); left.value = false; attempt.value++; };

    onMounted(() => {
      for (const el of [document.documentElement, document.body]) observer.observe(el, {attributes: true});
      scheme.addEventListener('change', onTheme);
    });
    onUnmounted(() => {
      stop();
      observer.disconnect();
      scheme.removeEventListener('change', onTheme);
    });
    return {left, attempt, open, onLoad, reopen};
  },
  template: `
  <section class="plugin-page" :aria-label="page.label">
    <div v-if="left" class="banner banner-info" role="alert">The page of this plugin was left.
      <button class="btn-sm" @click="reopen">Open it again</button></div>
    <iframe v-else :key="attempt" :ref="open" :src="page.url" :title="page.label" sandbox="allow-scripts allow-forms"
            referrerpolicy="no-referrer" @load="onLoad"></iframe>
  </section>
`,
};

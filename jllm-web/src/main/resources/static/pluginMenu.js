import {computed, reactive, ref} from './vendor/vue.esm-browser.prod.js';
import {api} from './api.js';

/** The screen shown: chat | settings | skills | admin | <plugin>/<item> (a menu item). */
export const view = ref('chat');

/** The items of the running plugins, sorted: {key, label, icon, order, url}. */
export const items = ref([]);

/** What the scripts of the plugins say about their items, by key: see updateItem. */
export const marks = reactive({});

/** `param`: what the open item was opened with; `count`: a new screen each time, also for the item already open. */
export const opened = reactive({param: null, count: 0});

export const menuItems = computed(() => items.value.filter(i => !(marks[i.key] || {}).hidden));
export const notices = computed(() => menuItems.value.filter(i => (marks[i.key] || {}).notice));

/** Reads the items of the plugins, then loads their stylesheets and runs their scripts. */
export async function loadPlugins() {
  let list = [];
  try { list = await api('/api/plugins'); } catch (e) { /* no plugin in the navigation */ }
  items.value = list.flatMap(p => p.items.map(i => ({...i, key: p.id + '/' + i.id})))
    .sort((a, b) => a.order - b.order || (a.key < b.key ? -1 : 1));
  for (const p of list) {
    if (p.style && !document.querySelector('link[href="' + p.style + '"]')) {
      document.head.append(Object.assign(document.createElement('link'), {rel: 'stylesheet', href: p.style}));
    }
    if (p.script) import('./' + p.script).catch(e => console.error('The script of the plugin ' + p.id + ' failed', e));
  }
}

/** Opens the item `<plugin>/<item>`; its component gets `param` as a prop. */
export function openItem(key, param = null) {
  opened.param = param;
  opened.count++;
  view.value = key;
}

/**
 * Changes what is shown of the item `<plugin>/<item>`, also while its screen is closed. Only the given fields change:
 * `badge`, a number after the label (nothing for 0 or null), `badgeLabel`, the same for a screen reader, `notice`, a line
 * in the chat with a button that opens the item, and `hidden`, which takes the item out of the menu.
 */
export function updateItem(key, fields) {
  marks[key] = {...marks[key], ...fields};
}

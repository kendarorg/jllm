import {computed, nextTick, onMounted, ref} from '../vendor/vue.esm-browser.prod.js';
import {api, put} from '../api.js';
import {toast} from '../store.js';
import PluginSettingsForm from './PluginSettingsForm.js';

/**
 * Administration of the plugins (/api/admin/plugins): every plugin found, on or off, with its settings for everybody,
 * and the order of the roles when a user has several.
 */
export default {
  components: {PluginSettingsForm},
  setup() {
    const plugins = ref(null);
    const problems = ref({});        // plugin id -> why it could not be switched
    const roles = ref([]);
    const order = ref([]);
    const savedOrder = ref([]);
    const adding = ref('');

    const load = async () => { plugins.value = (await api('/api/admin/plugins')).plugins; };
    const loadOrder = async () => {
      roles.value = (await api('/api/admin/roles')).map(r => r.name);
      savedOrder.value = (await api('/api/admin/plugins/_role-order')).order;
      order.value = [...savedOrder.value];
    };
    const reload = async () => {
      try { await load(); await loadOrder(); } catch (e) { toast(e.message, 'error'); }
    };

    async function change(p, body) {
      const view = await put('/api/admin/plugins/' + encodeURIComponent(p.id), body);
      plugins.value = plugins.value.map(x => x.id === p.id ? view : x);
      // the answer speaks of this change only; the list says what is still waiting for a restart
      try { await load(); } catch (e) { /* the answer is shown */ }
    }
    async function toggle(p, input) {
      delete problems.value[p.id];
      try {
        await change(p, {enabled: input.checked});
      } catch (e) {
        problems.value[p.id] = e.message;
        input.checked = p.enabled;
      }
    }
    const waiting = computed(() => (plugins.value || []).filter(p => p.restartRequired).map(p => p.id));

    const unordered = computed(() => roles.value.filter(r => !order.value.includes(r)).sort());
    const orderChanged = computed(() => order.value.join() !== savedOrder.value.join());
    async function move(i, by) {
      const l = [...order.value], [role] = l.splice(i, 1);
      l.splice(i + by, 0, role);
      order.value = l;
      await nextTick();
      // the focus stays on the role that moved, on the button that still works
      const at = i + by, dir = by < 0 ? (at > 0 ? 'up' : 'down') : (at < l.length - 1 ? 'down' : 'up');
      const el = document.getElementById('role-order-' + dir + '-' + role);
      if (el) el.focus();
    }
    const add = () => { if (adding.value) order.value = [...order.value, adding.value]; adding.value = ''; };
    async function saveOrder() {
      try {
        const r = await put('/api/admin/plugins/_role-order', {order: order.value});
        savedOrder.value = (r && r.order) || [...order.value];
        order.value = [...savedOrder.value];
        toast('Role order saved', 'success');
      } catch (e) { toast(e.message, 'error'); }
    }

    onMounted(reload);
    return {plugins, problems, change, toggle, waiting, order, adding, unordered, orderChanged, move, add, saveOrder};
  },
  template: `
  <div class="plugins-panel">
    <p>The plugins found on the server. A setting applies to everybody, unless a role or a user has its own value; it is used
      from the next call, or after a restart where marked. A loaded plugin is switched off and on
      at once: while it is off its calls are refused. One that is not loaded needs a restart to be switched on.</p>
    <p v-if="waiting.length" class="banner plugin-restart" role="alert">Restart the application to apply the changes of: {{ waiting.join(', ') }}.</p>
    <p v-if="!plugins" class="spinner"></p>
    <p v-else-if="!plugins.length" class="empty">No plugin was found.</p>
    <section v-for="p in plugins || []" :key="p.id" class="card plugin-card" :aria-labelledby="'plugin-' + p.id">
      <div class="plugin-head">
        <h3 :id="'plugin-' + p.id"><code>{{ p.id }}</code></h3>
        <span class="badge" :class="{ own: p.loaded && (p.enabled || p.code) }">{{ !p.loaded ? 'not loaded' : p.enabled || p.code ? 'loaded' : 'switched off' }}</span>
        <span v-if="p.restartRequired" class="badge warn">restart required</span>
        <small v-if="p.source" class="muted">{{ p.source }}</small>
        <label class="tp-check plugin-switch"><input type="checkbox" role="switch" :checked="p.enabled"
          :aria-label="'Enable ' + p.id" @change="toggle(p, $event.target)" /> Enabled</label>
      </div>
      <p>{{ p.description }}</p>
      <p v-if="problems[p.id]" class="banner banner-error" role="alert">{{ problems[p.id] }}</p>
      <p v-if="p.problem && p.problem !== problems[p.id]" class="banner banner-error">{{ p.problem }}</p>
      <ul v-if="p.connections && p.connections.length" class="plugin-connections" aria-label="Connections">
        <li v-for="c in p.connections" :key="c.name">{{ c.label }}
          <span class="muted">· {{ c.kind.toLowerCase() === 'token' ? 'pasted token' : 'login' }}, {{ c.perUser ? 'one for each user' : 'shared by every user' }}</span>
          <span v-if="!c.configured" class="badge warn plugin-badge">not configured</span></li>
      </ul>
      <details v-if="p.fields.length" class="plugin-settings">
        <summary>Settings</summary>
        <PluginSettingsForm :fields="p.fields" level="GLOBAL" :form-id="'plugin-global-' + p.id" :label="'Settings of ' + p.id"
                            :save="body => change(p, body)" />
      </details>
    </section>

    <section v-if="plugins" class="card plugin-card" aria-labelledby="role-order-title">
      <h3 id="role-order-title">Role order</h3>
      <p>When a user has several roles with a different value for a setting, the first role in this order wins. The roles that
        are not listed come after, by name.</p>
      <ol v-if="order.length" class="role-order">
        <li v-for="(r, i) in order" :key="r"><code>{{ r }}</code>
          <button type="button" class="btn-icon" :id="'role-order-up-' + r" :disabled="i === 0" :aria-label="'Move ' + r + ' up'" @click="move(i, -1)">↑</button>
          <button type="button" class="btn-icon" :id="'role-order-down-' + r" :disabled="i === order.length - 1" :aria-label="'Move ' + r + ' down'" @click="move(i, 1)">↓</button>
          <button type="button" class="btn-icon" :aria-label="'Remove ' + r + ' from the order'" @click="order = order.filter(x => x !== r)">✕</button></li>
      </ol>
      <p v-else class="empty">No order: by name.</p>
      <form v-if="unordered.length" class="inline-form" @submit.prevent="add">
        <select v-model="adding" aria-label="Role to add to the order">
          <option value="">add a role</option>
          <option v-for="r in unordered" :key="r" :value="r">{{ r }}</option>
        </select>
        <button type="submit" :disabled="!adding">Add</button>
      </form>
      <div class="row-actions"><button type="button" class="btn-primary" :disabled="!orderChanged" @click="saveOrder">Save order</button></div>
    </section>
  </div>
`,
};

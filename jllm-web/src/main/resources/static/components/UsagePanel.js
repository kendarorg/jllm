import {computed, onMounted, ref} from '../vendor/vue.esm-browser.prod.js';
import {api, post} from '../api.js';
import {toast} from '../store.js';

const PERIODS = [['month', 'This month'], ['week', 'This week'], ['day', 'Today'], ['total', 'Total']];

/**
 * Usage per user (/api/admin/usage): estimated cost, tokens, runs, tool calls, sandbox minutes and limit hits, with a CSV
 * export; the configuration warnings of /api/admin/warnings; and the install of the demo skills and flow
 * (/api/admin/demo/install). Runs, tool calls, sandbox time and limit hits count since this server process started.
 */
export default {
  setup() {
    const period = ref('month');
    const data = ref(null);
    const warnings = ref([]);
    const demoRoles = ref('');
    const guard = fn => async (...a) => { try { return await fn(...a); } catch (e) { toast(e.message, 'error'); } };
    const load = guard(async () => {
      data.value = await api('/api/admin/usage?period=' + encodeURIComponent(period.value));
      warnings.value = await api('/api/admin/warnings');
    });
    const rows = computed(() => (data.value && data.value.users) || []);
    const usd = n => '$' + Number(n || 0).toFixed(4);
    const hits = r => r.limitHits ? r.limitHits + ' (' + Object.entries(r.limitHitsByKey || {}).map(([k, v]) => k + ' ' + v).join(', ') + ')' : '0';
    const csvHref = computed(() => '/api/admin/usage.csv?period=' + encodeURIComponent(period.value));
    const installDemo = guard(async () => {
      const roles = demoRoles.value.split(',').map(s => s.trim()).filter(Boolean);
      const r = await post('/api/admin/demo/install', {roles});
      toast('Demo content: skills ' + (r.skills.join(', ') || 'none new') + '; flow ' + r.flow, 'success');
    });
    onMounted(load);
    return {PERIODS, period, data, rows, warnings, load, usd, hits, csvHref, demoRoles, installDemo};
  },
  template: `
  <div class="usage-panel">
    <div v-for="w in warnings" :key="w.code" class="banner banner-error" role="alert">{{ w.message }}</div>
    <h3>Usage per user</h3>
    <p class="muted small">Cost is the estimate of the spend ledger for the period. Runs, tool calls, sandbox minutes and limit hits count since this server process started; tokens are those of the chats the user still owns.</p>
    <div class="form-row">
      <label for="usage-period">Period</label>
      <select id="usage-period" v-model="period" @change="load"><option v-for="p in PERIODS" :key="p[0]" :value="p[0]">{{ p[1] }}</option></select>
      <button class="btn-sm" @click="load">Refresh</button>
      <a class="btn-sm" :href="csvHref" download>Export CSV</a>
    </div>
    <p v-if="data" class="muted small">{{ data.totals.users }} users · {{ usd(data.totals.estimatedCostUsd) }} · {{ data.totals.runs }} runs · {{ data.totals.inputTokens }} in / {{ data.totals.outputTokens }} out tokens · {{ data.totals.sandboxMinutes }} sandbox min · {{ data.totals.limitHits }} limit hits</p>
    <table class="admin-table">
      <thead><tr><th>User</th><th>Role</th><th>Est. cost</th><th>Tokens in</th><th>Tokens out</th><th>Chats</th><th>Runs</th><th>Tool calls</th><th>Sandbox min</th><th>Limit hits</th><th>Last seen</th></tr></thead>
      <tbody>
        <tr v-for="r in rows" :key="r.id">
          <td>{{ r.id }}</td><td>{{ r.role }}</td><td>{{ usd(r.estimatedCostUsd) }}<span v-if="r.unpricedTurns" class="muted" title="Turns without a price"> +{{ r.unpricedTurns }}?</span></td>
          <td>{{ r.inputTokens }}</td><td>{{ r.outputTokens }}</td><td>{{ r.chats }}</td><td>{{ r.runs }}</td><td>{{ r.toolCalls }}</td>
          <td>{{ r.sandboxMinutes }}</td><td>{{ hits(r) }}</td><td>{{ r.lastSeen || '' }}</td>
        </tr>
      </tbody>
    </table>

    <h3>Demo content</h3>
    <p class="muted small">Installs three sample skills and one flow (<code>getting-started-summary</code>); existing ones are kept. Users create their getting-started chat with <code>POST /api/me/getting-started</code>. Leave the roles empty to share the flow with everybody.</p>
    <div class="form-row">
      <input type="text" v-model="demoRoles" placeholder="Roles for the flow, comma separated (optional)" aria-label="Demo flow roles" />
      <button class="btn-sm" @click="installDemo">Install demo content</button>
    </div>
  </div>`,
};

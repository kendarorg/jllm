import {onMounted, onUnmounted, ref} from '../vendor/vue.esm-browser.prod.js';
import {api, post, put} from '../api.js';
import {toast} from '../store.js';

const enc = encodeURIComponent;

/**
 * Fast response tools: the runs kill switch (/api/admin/runs), the list of users by activity with the one-shot
 * disable and enable (/api/admin/active-users, /users/{id}/disable, /enable). Disabling blocks the sign-in, kills the
 * runs and stops the sandbox containers at once; the data stays.
 */
export default {
  setup() {
    const runs = ref({disabled: false});
    const message = ref('');
    const list = ref({users: [], total: 0});
    const busy = ref(false);
    let timer = null;
    const guard = fn => async (...a) => { busy.value = true; try { return await fn(...a); } catch (e) { toast(e.message, 'error'); } finally { busy.value = false; } };
    const load = async () => {
      runs.value = await api('/api/admin/runs');
      list.value = await api('/api/admin/active-users?limit=200');
    };
    const refresh = guard(load);
    const setRuns = guard(async off => {
      if (off && !confirm('Disable runs for everyone except administrators? Runs in progress are not cancelled.')) return;
      runs.value = await put('/api/admin/runs', {disabled: off, message: message.value.trim() || null});
      toast(off ? 'Runs disabled' : 'Runs enabled', 'success');
    });
    const disable = guard(async u => {
      const reason = prompt('Disable ' + u.id + '? Their sessions end, their runs are killed and their sandbox containers stopped at once. Data stays. Reason (optional):', '');
      if (reason === null) return;
      const r = await post('/api/admin/users/' + enc(u.id) + '/disable', {reason: reason.trim() || null});
      toast(r.complete ? u.id + ' disabled' : u.id + ' disabled, but: ' + r.steps, r.complete ? 'success' : 'error');
      await load();
    });
    const enable = guard(async u => {
      await post('/api/admin/users/' + enc(u.id) + '/enable', {});
      toast(u.id + ' enabled', 'success');
      await load();
    });
    const usd = v => '$' + (v || 0).toFixed(2);
    const hits = u => u.limitHits.total ? u.limitHits.total + ' (' + Object.entries(u.limitHits.byKey).map(([k, v]) => k + ' ' + v).join(', ') + ')' : '0';
    onMounted(() => { refresh().catch(() => {}); timer = setInterval(() => load().catch(() => {}), 10000); });
    onUnmounted(() => clearInterval(timer));
    return {runs, message, list, busy, refresh, setRuns, disable, enable, usd, hits};
  },
  template: `
  <div class="safety-panel">
    <h3>Runs kill switch</h3>
    <p class="muted small">While runs are disabled, everyone except administrators gets a clear 503 when a run starts. Chats stay readable, the readiness probe is not affected, runs already in progress are not cancelled.</p>
    <div class="form-row">
      <span>State: <strong>{{ runs.disabled ? 'RUNS DISABLED' : 'runs enabled' }}</strong><span v-if="runs.disabled && runs.by"> · by {{ runs.by }} since {{ runs.since }}</span><span v-if="runs.message"> · {{ runs.message }}</span></span>
      <input type="text" v-model="message" placeholder="Message for the users" maxlength="500" aria-label="Runs disabled message" />
      <button class="btn-sm" :disabled="busy" @click="setRuns(true)">{{ runs.disabled ? 'Change message' : 'Disable runs' }}</button>
      <button class="btn-sm" :disabled="busy || !runs.disabled" @click="setRuns(false)">Enable runs</button>
    </div>

    <h3>Users by activity</h3>
    <p class="muted small">Busiest first. Last seen and limit hits are kept by this server process (a restart forgets them). Spend is the estimate of the cost ledger.</p>
    <button class="btn-sm" :disabled="busy" @click="refresh">Refresh</button>
    <table class="admin-table">
      <thead><tr><th>User</th><th>Role</th><th>Runs now</th><th>Last seen</th><th>Limit hits</th><th>Spend today</th><th>Spend month</th><th></th></tr></thead>
      <tbody>
        <tr v-for="u in list.users" :key="u.id" :class="{muted: u.disabled}">
          <td>{{ u.id }}<span v-if="u.disabled" class="badge" :title="(u.disabledReason || '') + ' by ' + u.disabledBy"> disabled</span></td>
          <td>{{ u.role }}</td>
          <td>{{ u.runs }}</td>
          <td>{{ u.lastSeen || '' }}</td>
          <td>{{ hits(u) }}</td>
          <td>{{ usd(u.spendDayUsd) }}</td>
          <td>{{ usd(u.spendMonthUsd) }}</td>
          <td>
            <button v-if="!u.disabled" class="btn-sm" :disabled="busy" @click="disable(u)">Disable</button>
            <button v-else class="btn-sm" :disabled="busy" @click="enable(u)">Enable</button>
          </td>
        </tr>
      </tbody>
    </table>
    <p v-if="list.total > list.users.length" class="muted small">Showing {{ list.users.length }} of {{ list.total }}.</p>
  </div>`,
};

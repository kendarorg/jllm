import {computed, onMounted, ref} from '../vendor/vue.esm-browser.prod.js';
import {api, post} from '../api.js';
import {toast} from '../store.js';

const PERIODS = [['month', 'This month'], ['week', 'This week'], ['day', 'Today'], ['total', 'Total']];

/**
 * Spend of every user in a period against their budget (/api/admin/spend): role, spend, budget, share used and
 * unpriced turns, highest spend first; a CSV export of the table; a reset of one user's spend of the period. The cost is
 * an estimate from the provider prices; the budget is the cost-budget of the role (or the user's own limit).
 */
export default {
  setup() {
    const period = ref('month');
    const data = ref(null);
    const guard = fn => async (...a) => { try { return await fn(...a); } catch (e) { toast(e.message, 'error'); } };
    const load = guard(async () => { data.value = await api('/api/admin/spend?period=' + encodeURIComponent(period.value)); });
    const rows = computed(() => (data.value && data.value.users) || []);
    const usd = n => '$' + Number(n || 0).toFixed(4);
    const pct = r => r.percentUsed === null || r.percentUsed === undefined ? null : r.percentUsed;
    const barWidth = r => Math.min(100, pct(r) || 0) + '%';
    const barColor = r => pct(r) >= 100 ? 'var(--red)' : pct(r) >= 80 ? 'var(--yellow)' : 'var(--green)';
    const reset = guard(async r => {
      if (!confirm('Reset the spend of ' + r.id + ' for ' + data.value.period + '? This cannot be undone.')) return;
      await post('/api/admin/users/' + encodeURIComponent(r.id) + '/spend/reset', {period: data.value.period});
      toast('Spend of ' + r.id + ' reset', 'success');
      await load();
    });
    const cell = v => {
      const s = v === null || v === undefined ? '' : String(v);
      return /[",\n]/.test(s) ? '"' + s.replace(/"/g, '""') + '"' : s;
    };
    const exportCsv = () => {
      if (!data.value) return;
      const head = ['user', 'name', 'role', 'period', 'spend_usd', 'unpriced_turns', 'budget_usd', 'budget_period', 'percent_used'];
      const lines = [head.join(',')].concat(rows.value.map(r => [r.id, r.name, r.role, data.value.period, r.spendUsd,
        r.unpricedTurns, r.limitUsd, r.budgetPeriod, r.percentUsed].map(cell).join(',')));
      const url = URL.createObjectURL(new Blob([lines.join('\n') + '\n'], {type: 'text/csv'}));
      const a = document.createElement('a');
      a.href = url; a.download = 'spend-' + data.value.period + '.csv';
      document.body.appendChild(a); a.click(); a.remove();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    };
    onMounted(load);
    return {PERIODS, period, data, rows, load, usd, pct, barWidth, barColor, reset, exportCsv};
  },
  template: `
  <div class="spend-panel">
    <div class="form-row">
      <div class="field-sm">
        <label for="spend-period">Period</label>
        <select id="spend-period" v-model="period" @change="load">
          <option v-for="p in PERIODS" :key="p[0]" :value="p[0]">{{ p[1] }}</option>
        </select>
      </div>
      <button class="btn-sm" @click="load">Refresh</button>
      <button class="btn-sm" :disabled="!rows.length" @click="exportCsv">Export CSV</button>
    </div>
    <p v-if="data" class="muted small">Period <code>{{ data.period }}</code> (UTC) · total {{ usd(data.totalUsd) }}.
      Estimated from the provider prices; a turn on a provider without a price counts as 0 and is listed as unpriced.
      A budget is shown for the period it is set in.</p>
    <table v-if="data" class="grid">
      <thead><tr><th>User</th><th>Role</th><th>Spend</th><th>Budget</th><th>Used</th><th>Unpriced turns</th><th></th></tr></thead>
      <tbody>
        <tr v-for="r in rows" :key="r.id">
          <td><code>{{ r.id }}</code> <small class="muted">{{ r.name }}</small></td>
          <td>{{ r.role }}</td>
          <td>{{ usd(r.spendUsd) }}</td>
          <td><template v-if="r.limitUsd !== null">\${{ r.limitUsd }}<span v-if="r.personalLimit" class="badge own" title="The user's own limit">own</span></template>
              <small v-else-if="r.budgetPeriod" class="muted">per {{ r.budgetPeriod }}</small>
              <small v-else class="muted">none</small></td>
          <td>
            <div v-if="pct(r) !== null" class="spend-bar" role="img" :aria-label="pct(r) + ' percent of the budget used'"
                 style="display:inline-block;width:8rem;height:0.6rem;background:var(--border);border-radius:3px;vertical-align:middle;overflow:hidden">
              <div :style="{width: barWidth(r), height: '100%', background: barColor(r)}"></div>
            </div>
            <small v-if="pct(r) !== null"> {{ pct(r) }}%</small>
          </td>
          <td>{{ r.unpricedTurns || '' }}<span v-if="r.unpricedTurns" class="badge warn" title="The total is a lower bound">partial</span></td>
          <td class="row-actions"><button class="btn-sm" :disabled="!r.spendUsd" @click="reset(r)"
                  :aria-label="'Reset the spend of ' + r.id">Reset</button></td>
        </tr>
      </tbody>
    </table>
    <p v-else class="spinner"></p>
  </div>
`,
};

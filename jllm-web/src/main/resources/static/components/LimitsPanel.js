import {onMounted, reactive, ref} from '../vendor/vue.esm-browser.prod.js';
import {api, put} from '../api.js';
import {toast} from '../store.js';

/**
 * Administration of the run limits of the settings (/api/admin/config/limits): the sub-agent timeouts
 * (execution.subAgentTimeoutSeconds, execution.subAgentBatchTimeoutSeconds) and the opt-in extra turns
 * (loop.turnExtension). An empty field removes the stored value, so the default applies. They apply from the next run, no
 * restart; a user can have their own values (Users tab, Limits).
 */
export default {
  setup() {
    const limits = ref(null);        // the server's answer: stored values, defaults, maximums
    const notice = ref('');
    const form = reactive({subAgentTimeoutSeconds: '', subAgentBatchTimeoutSeconds: '', enabled: 'default',
      maxExtensions: '', maxTurnsPerExtension: ''});

    const guard = fn => async (...a) => { try { return await fn(...a); } catch (e) { toast(e.message, 'error'); } };
    const text = v => v === null || v === undefined ? '' : String(v);
    const fill = l => {
      limits.value = l;
      const t = l.turnExtension || {};
      Object.assign(form, {subAgentTimeoutSeconds: text(l.subAgentTimeoutSeconds),
        subAgentBatchTimeoutSeconds: text(l.subAgentBatchTimeoutSeconds),
        enabled: t.enabled === true ? 'on' : t.enabled === false ? 'off' : 'default',
        maxExtensions: text(t.maxExtensions), maxTurnsPerExtension: text(t.maxTurnsPerExtension)});
    };
    const load = guard(async () => { fill(await api('/api/admin/config/limits')); });
    // empty = remove the stored value; anything else goes to the server, which validates it
    const num = v => v === '' || v === null ? null : Number(v);

    const save = guard(async () => {
      const r = await put('/api/admin/config/limits', {
        subAgentTimeoutSeconds: num(form.subAgentTimeoutSeconds),
        subAgentBatchTimeoutSeconds: num(form.subAgentBatchTimeoutSeconds),
        turnExtension: {enabled: form.enabled === 'on' ? true : form.enabled === 'off' ? false : null,
          maxExtensions: num(form.maxExtensions), maxTurnsPerExtension: num(form.maxTurnsPerExtension)}});
      fill(r);
      notice.value = 'Saved. The limits apply from the next run.';
    });

    onMounted(load);
    return {limits, form, notice, save, load};
  },
  template: `
  <div class="limits-panel">
    <p class="muted">Run limits of the settings. An empty field removes the stored value and the default applies.
      Changes apply from the next run. A user can have their own values (Users tab, Limits button): theirs win over these.</p>
    <p v-if="notice" class="banner" role="status">{{ notice }}</p>
    <form v-if="limits" class="card" @submit.prevent="save">
      <label for="lim-sub">Sub-agent timeout, seconds (default {{ limits.defaults.subAgentTimeoutSeconds }}, up to {{ limits.maximums.timeoutSeconds }})</label>
      <input id="lim-sub" type="number" min="1" :max="limits.maximums.timeoutSeconds" step="1" v-model="form.subAgentTimeoutSeconds"
             :placeholder="String(limits.defaults.subAgentTimeoutSeconds)" />
      <label for="lim-batch">Whole <code>task</code> call timeout, seconds (default {{ limits.defaults.subAgentBatchTimeoutSeconds }}, up to {{ limits.maximums.timeoutSeconds }})</label>
      <input id="lim-batch" type="number" min="1" :max="limits.maximums.timeoutSeconds" step="1" v-model="form.subAgentBatchTimeoutSeconds"
             :placeholder="String(limits.defaults.subAgentBatchTimeoutSeconds)" />
      <label for="lim-ext">Extra turns on request (<code>request_more_turns</code>)</label>
      <select id="lim-ext" v-model="form.enabled">
        <option value="default">default ({{ limits.defaults.turnExtension.enabled ? 'on' : 'off' }})</option>
        <option value="on">on</option>
        <option value="off">off</option>
      </select>
      <label for="lim-max">Extensions per run (default {{ limits.defaults.turnExtension.maxExtensions }}, up to {{ limits.maximums.maxExtensions }})</label>
      <input id="lim-max" type="number" min="1" :max="limits.maximums.maxExtensions" step="1" v-model="form.maxExtensions"
             :placeholder="String(limits.defaults.turnExtension.maxExtensions)" />
      <label for="lim-turns">Turns per extension (default {{ limits.defaults.turnExtension.maxTurnsPerExtension }}, up to {{ limits.maximums.maxTurnsPerExtension }})</label>
      <input id="lim-turns" type="number" min="1" :max="limits.maximums.maxTurnsPerExtension" step="1" v-model="form.maxTurnsPerExtension"
             :placeholder="String(limits.defaults.turnExtension.maxTurnsPerExtension)" />
      <div class="row-actions">
        <button class="btn-primary" type="submit">Save</button>
        <button class="btn-sm" type="button" @click="load">Reload</button>
      </div>
    </form>
    <p v-else class="spinner"></p>
  </div>
`,
};

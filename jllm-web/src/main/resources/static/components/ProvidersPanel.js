import {onMounted, reactive, ref} from '../vendor/vue.esm-browser.prod.js';
import {api, del, post, put} from '../api.js';
import {connectSource, toast} from '../store.js';

const enc = encodeURIComponent;
const TYPES = ['anthropic', 'openai', 'openaiGpt62', 'gemini', 'grok', 'qwen', 'llamacpp', 'ollama', 'litellm', 'fake'];
const PRICE_KEYS = {input: 'input_cost_per_token', output: 'output_cost_per_token',
  cacheRead: 'cache_read_input_token_cost', cacheCreation: 'cache_creation_input_token_cost',
  reasoning: 'output_cost_per_reasoning_token'};
const MILLION = 1e6;

/** The one place that converts between the screen (USD per 1M tokens) and the stored form (USD per token). */
export const pricing = {
  toForm(stored) {
    const o = {};
    for (const [f, k] of Object.entries(PRICE_KEYS)) {
      const v = stored && stored[k];
      o[f] = typeof v === 'number' ? Number((v * MILLION).toPrecision(12)) : null;
    }
    return o;
  },
  toStored(form) {
    const o = {};
    for (const [f, k] of Object.entries(PRICE_KEYS)) {
      const v = form[f];
      if (v !== null && v !== undefined && v !== '') o[k] = Number(v) / MILLION;
    }
    return Object.keys(o).length ? o : null;
  },
  /** A pasted LiteLLM model entry: takes the price keys, ignores the rest. */
  fromLiteLlm(text) {
    let j;
    try { j = JSON.parse(text); } catch (e) { throw new Error('Not valid JSON: ' + e.message); }
    if (!j || typeof j !== 'object' || Array.isArray(j)) throw new Error('Paste a single model entry (a JSON object)');
    const stored = {};
    for (const k of Object.values(PRICE_KEYS)) if (typeof j[k] === 'number') stored[k] = j[k];
    if (!Object.keys(stored).length) throw new Error('No price found in the entry');
    return pricing.toForm(stored);
  },
};
const FLOWS =['authorization_code', 'device_code', 'client_credentials'];

/**
 * Administration of the LLM providers (/api/admin/providers): connection, how each user authenticates (shared key,
 * own key, own OAuth login), and the state of every user's credential. A key or a client secret is only ever an
 * ${ENV_VAR} reference; a user's credential is only shown as present or absent. A change is applied to the running
 * server: runs in progress keep their model, the next run uses the new one.
 */
export default {
  setup() {
    const providers = ref([]);
    const editing = ref(null);       // {isNew, form}
    const usersOf = ref(null);       // {name, users}
    const notice = ref('');
    const defaultName = ref(null);
    const results = reactive({});    // provider name -> last test answer
    const testing = ref('');

    const guard = fn => async (...a) => { try { return await fn(...a); } catch (e) { toast(e.message, 'error'); } };
    const load = guard(async () => {
      providers.value = await api('/api/admin/providers');
      defaultName.value = (await api('/api/admin/providers/_default')).defaultProvider;
    });

    const blank = () => reactive({
      name: '', type: 'openai', baseUrl: '', apiKey: '', model: '', contextTokens: null, order: null, fast: false, grounding: false, latencyMs: null,
      userAuth: '', allowGlobalFallback: false, provisioned: false, forgetAll: false, oldUserAuth: '', connectedUsers: 0,
      oauth: {flow: 'authorization_code', issuer: '', authorizationUrl: '', tokenUrl: '', clientId: '', clientSecret: '', scopes: '', sharedAllow: ''},
      headers: '', price: pricing.toForm(null), litellm: ''});
    const newProvider = () => { editing.value = {isNew: true, form: blank()}; };
    const edit = p => {
      const f = blank();
      Object.assign(f, {name: p.name, type: p.type || p.name, baseUrl: p.baseUrl || '', apiKey: p.apiKey || '',
        model: p.model || '', contextTokens: p.contextTokens ?? null, order: p.order ?? null, fast: !!p.fast, grounding: !!p.grounding, latencyMs: p.latencyMs ?? null,
        userAuth: p.userAuth || '', oldUserAuth: p.userAuth || '', connectedUsers: p.connectedUsers || 0,
        allowGlobalFallback: !!p.allowGlobalFallback, provisioned: !!p.provisioned, price: pricing.toForm(p.pricing),
        headers: Object.entries(p.headers || {}).map(([k, v]) => k + ': ' + v).join('\n')});
      const o = p.oauth || {};
      Object.assign(f.oauth, {flow: o.flow || 'authorization_code', issuer: o.issuer || '',
        authorizationUrl: o.authorizationUrl || '', tokenUrl: o.tokenUrl || '', clientId: o.clientId || '',
        clientSecret: p.clientSecret || '', scopes: (o.scopes || []).join(' '),
        sharedAllow: (o.sharedAllow || []).join(', ')});
      editing.value = {isNew: false, form: f, hadKey: p.apiKeySet && !p.apiKey};
    };

    const modeChanged = () => editing.value && !editing.value.isNew
      && editing.value.form.userAuth !== editing.value.form.oldUserAuth && editing.value.form.connectedUsers > 0;

    const body = f => {
      const b = {type: f.type, baseUrl: f.baseUrl.trim() || null, model: f.model.trim() || null,
        contextTokens: f.contextTokens || null, order: f.order === '' ? null : f.order, fast: f.fast || null,
        grounding: f.type === 'gemini' && f.grounding ? true : null,
        latencyMs: f.type === 'fake' && f.latencyMs ? f.latencyMs : null,
        userAuth: f.userAuth || null, allowGlobalFallback: f.userAuth && f.allowGlobalFallback ? true : null,
        provisioned: f.type === 'litellm' && f.userAuth === 'token' && f.provisioned ? true : null};
      // an empty key field keeps the stored one (it is never shown); only an ${ENV_VAR} reference is accepted
      if (f.apiKey.trim()) b.apiKey = f.apiKey.trim();
      const h = {};
      f.headers.split('\n').map(l => l.trim()).filter(Boolean).forEach(l => {
        const i = l.indexOf(':');
        if (i > 0) h[l.slice(0, i).trim()] = l.slice(i + 1).trim();
      });
      b.headers = Object.keys(h).length ? h : null;
      b.pricing = pricing.toStored(f.price);
      if (f.userAuth === 'oauth') {
        const o = f.oauth;
        b.oauth = {flow: o.flow, issuer: o.issuer.trim() || null, authorizationUrl: o.authorizationUrl.trim() || null,
          tokenUrl: o.tokenUrl.trim() || null, clientId: o.clientId.trim() || null,
          clientSecret: o.clientSecret.trim() || null, scopes: o.scopes.trim() ? o.scopes.trim().split(/\s+/) : null,
          sharedAllow: o.sharedAllow.trim() ? o.sharedAllow.split(',').map(x => x.trim()).filter(Boolean) : null};
      } else b.oauth = null;
      return b;
    };

    const importLiteLlm = () => {
      const f = editing.value.form;
      try { Object.assign(f.price, pricing.fromLiteLlm(f.litellm)); f.litellm = ''; }
      catch (e) { toast(e.message, 'error'); }
    };

    const save = guard(async () => {
      const f = editing.value.form;
      const q = f.forgetAll && modeChanged() ? '?forgetAll=true' : '';
      const r = await put('/api/admin/providers/' + enc(f.name.trim()) + q, body(f));
      editing.value = null;
      notice.value = 'Saved and applied.'
        + (r.notices && r.notices.length ? ' ' + r.notices.join('. ') + '.' : '')
        + (r.orphanedCredentials ? ' ' + r.orphanedCredentials + ' stored credential(s) of the old mode remain; remove them from the user list.' : '')
        + (r.forgotten ? ' ' + r.forgotten + ' stored credential(s) of the old mode were removed.' : '');
      await load();
    });
    const remove = guard(async p => {
      if (!confirm('Remove the provider ' + p.name + ' from the settings?')) return;
      const forget = p.connectedUsers > 0 && confirm('Also remove the ' + p.connectedUsers + ' stored user credential(s) of ' + p.name + '?');
      await del('/api/admin/providers/' + enc(p.name) + (forget ? '?forgetAll=true' : ''));
      notice.value = 'Removed.';
      await load();
    });

    const showUsers = guard(async p => {
      usersOf.value = {name: p.name, users: await api('/api/admin/providers/' + enc(p.name) + '/users')};
    });
    const revoke = guard(async u => {
      if (!confirm('Remove the credential of ' + u.id + ' for ' + usersOf.value.name + '?')) return;
      await del('/api/admin/providers/' + enc(usersOf.value.name) + '/users/' + enc(u.id));
      await showUsers({name: usersOf.value.name});
      await load();
    });
    const connectShared = guard(async p => {
      await connectSource('provider:' + p.name, true);
      toast('Finish the login in the new tab, then refresh the list');
    });
    const disconnectShared = guard(async p => {
      if (!confirm('Disconnect the shared account of ' + p.name + '?')) return;
      await del('/api/admin/providers/' + enc(p.name) + '/shared');
      await load();
    });
    const runTest = guard(async p => {
      testing.value = p.name;
      try {
        results[p.name] = await post('/api/admin/providers/' + enc(p.name) + '/test');
      } finally { testing.value = ''; }
    });
    const setDefault = guard(async p => {
      const r = await put('/api/admin/providers/_default', {name: p && p.name});
      notice.value = (r.defaultProvider ? 'Default provider: ' + r.defaultProvider + '. ' : 'Default provider cleared. ')
        + (r.notices || []).join('. ');
      await load();
    });
    // the fallback chain is the providers with an order, by order; moving swaps two neighbours and renumbers
    const chain = () => providers.value.filter(p => p.order != null).sort((a, b) => a.order - b.order).map(p => p.name);
    const saveChain = guard(async names => {
      const r = await put('/api/admin/providers/_order', {names});
      notice.value = 'Order saved.' + (r.notices && r.notices.length ? ' ' + r.notices.join('. ') + '.' : '');
      await load();
    });
    const move = (p, d) => {
      const c = chain();
      const i = c.indexOf(p.name);
      if (i < 0) { c.push(p.name); } else {
        const j = i + d;
        if (j < 0 || j >= c.length) return;
        [c[i], c[j]] = [c[j], c[i]];
      }
      return saveChain(c);
    };
    const unchain = p => saveChain(chain().filter(n => n !== p.name));
    const SHARED = {connected: 'connected', expired: 'expired', failed: 'failed', none: 'not connected',
      'service-ok': 'service account'};
    const sharedLabel = p => SHARED[p.sharedState] || p.sharedState;
    const mode = p => p.userAuth === 'token' ? 'own key' : p.userAuth === 'oauth' ? 'own OAuth login' : 'global key';

    onMounted(load);
    return {TYPES, FLOWS, providers, editing, usersOf, notice, newProvider, edit, save, remove, showUsers, revoke,
      connectShared, disconnectShared, sharedLabel, mode, modeChanged, importLiteLlm, defaultName, results, testing,
      runTest, setDefault, move, unchain};
  },
  template: `
  <div class="providers-panel">
    <p class="muted">LLM providers of the settings. A provider can have a <b>global key</b> and, besides it, let each user
      add their own key (Settings, Connections) or log in with OAuth. A user's own credential always wins; users without
      one may use the shared account or global key only if you allow it. Keys and client secrets are <code>\${ENV_VAR}</code> references, never
      typed here. A user's credential is only shown as present or absent. Changes apply to the running server.</p>
    <p v-if="notice" class="banner" role="status">{{ notice }}</p>

    <form v-if="editing" class="card" @submit.prevent="save">
      <label for="pv-name">Name</label>
      <input id="pv-name" type="text" v-model="editing.form.name" :disabled="!editing.isNew"
             pattern="[A-Za-z0-9][A-Za-z0-9_.\\-]{0,63}" required />
      <label for="pv-type">Type</label>
      <select id="pv-type" v-model="editing.form.type"><option v-for="t in TYPES" :key="t" :value="t">{{ t }}</option></select>
      <label v-if="editing.form.type !== 'fake'" for="pv-url">Base URL (empty = the default of the type)</label>
      <input v-if="editing.form.type !== 'fake'" id="pv-url" type="text" v-model="editing.form.baseUrl" />
      <label for="pv-model">Model</label>
      <input id="pv-model" type="text" v-model="editing.form.model" />
      <label v-if="editing.form.type !== 'fake'" for="pv-key">Global key (optional; an <code>\${ENV_VAR}</code> reference{{ editing.hadKey ? '; empty keeps the stored one' : '' }})</label>
      <input v-if="editing.form.type !== 'fake'" id="pv-key" type="text" v-model="editing.form.apiKey" placeholder="\${ANTHROPIC_API_KEY}" autocomplete="off" />
      <label v-if="editing.form.type === 'fake'" for="pv-latency">Latency (ms before each reply and between stream chunks)</label>
      <input v-if="editing.form.type === 'fake'" id="pv-latency" type="number" min="0" v-model.number="editing.form.latencyMs" />
      <label for="pv-ctx">Context tokens</label>
      <input id="pv-ctx" type="number" min="0" v-model.number="editing.form.contextTokens" />
      <label for="pv-order">Fallback order (empty = never a fallback)</label>
      <input id="pv-order" type="number" min="0" v-model.number="editing.form.order" />
      <label><input type="checkbox" v-model="editing.form.fast" /> Serves the helper calls (only one provider can)</label>
      <label v-if="editing.form.type === 'gemini'"><input type="checkbox" v-model="editing.form.grounding" /> Always ground with Google Search (every request; queries leave to Google; extra cost). Per-chat alternatives: the google_search, google_url_context and google_code_execution tools, off until turned on</label>

      <label for="pv-auth">Users</label>
      <select id="pv-auth" v-model="editing.form.userAuth">
        <option value="">Everyone uses the global key</option>
        <option value="token">Users may add their own API key</option>
        <option value="oauth">Users log in with their own OAuth account</option>
      </select>
      <p v-if="modeChanged()" class="banner banner-error">This provider has {{ editing.form.connectedUsers }} user credential(s)
        stored for the old mode; they stop working. <label><input type="checkbox" v-model="editing.form.forgetAll" /> Remove them
        when saving</label></p>
      <label v-if="editing.form.userAuth"><input type="checkbox" v-model="editing.form.allowGlobalFallback" /> Shared
        account/key enabled: a user who has not added their own credential may use the shared OAuth account, the service account or the global key (off: they must add one first)</label>
      <label v-if="editing.form.type === 'litellm' && editing.form.userAuth === 'token'"><input type="checkbox" v-model="editing.form.provisioned" />
        Keys made by the server: each user gets a LiteLLM key with the limits of their role (jllm.litellm); users cannot enter one</label>
      <fieldset v-if="editing.form.userAuth === 'oauth'" class="role-modes">
        <legend>OAuth</legend>
        <label for="pv-flow">Flow</label>
        <select id="pv-flow" v-model="editing.form.oauth.flow"><option v-for="f in FLOWS" :key="f" :value="f">{{ f }}</option></select>
        <label for="pv-iss">Issuer</label>
        <input id="pv-iss" type="text" v-model="editing.form.oauth.issuer" />
        <label for="pv-au">Authorization URL (wins over the issuer)</label>
        <input id="pv-au" type="text" v-model="editing.form.oauth.authorizationUrl" />
        <label for="pv-tu">Token URL (wins over the issuer)</label>
        <input id="pv-tu" type="text" v-model="editing.form.oauth.tokenUrl" />
        <label for="pv-cid">Client id</label>
        <input id="pv-cid" type="text" v-model="editing.form.oauth.clientId" />
        <label for="pv-cs">Client secret (<code>\${ENV_VAR}</code>, empty = public client)</label>
        <input id="pv-cs" type="text" v-model="editing.form.oauth.clientSecret" autocomplete="off" />
        <label for="pv-sc">Scopes (space separated)</label>
        <input id="pv-sc" type="text" v-model="editing.form.oauth.scopes" />
        <label for="pv-sa">Who may use the shared account (user ids and <code>role:name</code>, comma separated; empty = everyone)</label>
        <input id="pv-sa" type="text" v-model="editing.form.oauth.sharedAllow" />
      </fieldset>
      <label for="pv-h">Extra headers (one <code>Name: value</code> per line)</label>
      <textarea id="pv-h" v-model="editing.form.headers" rows="3"></textarea>
      <fieldset class="role-modes">
        <legend>Pricing (USD per 1M tokens)</legend>
        <label for="pv-pin">Input</label>
        <input id="pv-pin" type="number" min="0" step="any" v-model.number="editing.form.price.input" />
        <label for="pv-pout">Output</label>
        <input id="pv-pout" type="number" min="0" step="any" v-model.number="editing.form.price.output" />
        <label for="pv-pcr">Cache read</label>
        <input id="pv-pcr" type="number" min="0" step="any" v-model.number="editing.form.price.cacheRead" />
        <label for="pv-pcc">Cache creation</label>
        <input id="pv-pcc" type="number" min="0" step="any" v-model.number="editing.form.price.cacheCreation" />
        <label for="pv-prs">Reasoning (empty = priced as output)</label>
        <input id="pv-prs" type="number" min="0" step="any" v-model.number="editing.form.price.reasoning" />
        <label for="pv-pll">Import LiteLLM entry (one model of model_prices_and_context_window.json)</label>
        <textarea id="pv-pll" v-model="editing.form.litellm" rows="4"></textarea>
        <button class="btn-sm" type="button" :disabled="!editing.form.litellm.trim()" @click="importLiteLlm">Import LiteLLM entry</button>
      </fieldset>
      <div class="row-actions">
        <button class="btn-primary" type="submit" :disabled="!editing.form.name">Save</button>
        <button class="btn-sm" type="button" @click="editing = null">Cancel</button>
      </div>
    </form>

    <template v-else>
      <table class="grid">
        <thead><tr><th>Name</th><th>Type</th><th>Model</th><th>Authentication</th><th>Users</th><th>Order</th><th></th></tr></thead>
        <tbody>
          <tr v-for="p in providers" :key="p.name">
            <td><code>{{ p.name }}</code><span v-if="p.fast" class="badge">helper</span><span v-if="p.name === defaultName" class="badge">default</span>
              <div v-if="results[p.name]" class="muted" role="status">{{ results[p.name].ok ? 'Test ok (' + results[p.name].latencyMs + ' ms)' : 'Test failed: ' + results[p.name].error }}</div></td>
            <td>{{ p.type || p.name }}</td>
            <td>{{ p.model || '' }}</td>
            <td>{{ mode(p) }}<span v-if="p.allowGlobalFallback" class="muted"> · users without their own credential may use the shared account/key</span>
              <div v-if="p.userAuth === 'oauth'" class="muted">Shared account: {{ sharedLabel(p) }}</div></td>
            <td><span v-if="p.userAuth">{{ p.connectedUsers }} connected</span></td>
            <td class="row-actions">{{ p.order ?? '-' }}
              <button class="btn-sm" :aria-label="'Move ' + p.name + ' up'" @click="move(p, -1)">Up</button>
              <button class="btn-sm" :aria-label="'Move ' + p.name + ' down'" @click="move(p, 1)">Down</button>
              <button v-if="p.order != null" class="btn-sm" @click="unchain(p)">No fallback</button></td>
            <td class="row-actions">
              <button class="btn-sm" :disabled="testing === p.name" @click="runTest(p)">{{ testing === p.name ? 'Testing...' : 'Test' }}</button>
              <button v-if="p.name !== defaultName" class="btn-sm" @click="setDefault(p)">Make default</button>
              <button v-else class="btn-sm" @click="setDefault(null)">Clear default</button>
              <button class="btn-sm" @click="edit(p)">Edit</button>
              <button v-if="p.userAuth" class="btn-sm" @click="showUsers(p)">Users</button>
              <button v-if="p.userAuth === 'oauth' && !p.sharedServiceAccount" class="btn-sm" @click="connectShared(p)">Connect shared account</button>
              <button v-if="p.userAuth === 'oauth' && !p.sharedServiceAccount && p.sharedState !== 'none'" class="btn-sm" @click="disconnectShared(p)">Disconnect shared</button>
              <button class="btn-danger" @click="remove(p)">Remove</button>
            </td>
          </tr>
          <tr v-if="!providers.length"><td colspan="7" class="empty">No provider in the settings: the built-in names are used.</td></tr>
        </tbody>
      </table>
      <button class="btn-primary" @click="newProvider">New provider</button>

      <div v-if="usersOf" class="card">
        <h3>Credentials for <code>{{ usersOf.name }}</code></h3>
        <table class="grid">
          <thead><tr><th>User</th><th>State</th><th></th></tr></thead>
          <tbody>
            <tr v-for="u in usersOf.users" :key="u.id">
              <td>{{ u.name || u.id }} <span class="muted">({{ u.id }})</span></td>
              <td>{{ u.connected ? 'connected' : 'not connected' }}</td>
              <td class="row-actions"><button v-if="u.connected" class="btn-danger" @click="revoke(u)">Revoke</button></td>
            </tr>
          </tbody>
        </table>
        <button class="btn-sm" @click="usersOf = null">Close</button>
      </div>
    </template>
  </div>`,
};

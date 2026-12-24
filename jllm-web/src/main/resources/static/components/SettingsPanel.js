import {onMounted, reactive, ref} from '../vendor/vue.esm-browser.prod.js';
import {api, del, post, put} from '../api.js';
import {connectSource, toast} from '../store.js';
import ToolPicker from './ToolPicker.js';
import PluginLevelPanel from './PluginLevelPanel.js';

const TABS = [['password', 'Password'], ['tools', 'Tools'], ['sandbox', 'Sandbox'], ['connections', 'Connections'], ['plugins', 'Plugins']];

/** The signed-in user's own settings. Every change applies to all their chats from the next turn. */
export default {
  components: {ToolPicker, PluginLevelPanel},
  props: {me: {type: Object, required: true}},
  emits: ['password-changed'],
  setup(props, {emit}) {
    const tab = ref('password');

    // password
    const pw = reactive({current: '', next: '', repeat: '', error: ''});
    async function changePassword() {
      pw.error = '';
      if (pw.next !== pw.repeat) { pw.error = 'The two new passwords differ'; return; }
      try {
        await post('/api/me/password', {current: pw.current, next: pw.next});
        pw.current = pw.next = pw.repeat = '';
        toast('Password changed; other sessions were signed out', 'success');
        emit('password-changed');
      } catch (e) { pw.error = e.message; }
    }

    // tools
    const catalog = ref(null);
    const disabled = ref([]);
    const toolsDirty = ref(false);
    async function loadTools() {
      try {
        const r = await api('/api/me/tools');
        catalog.value = r;
        disabled.value = r.disabled || [];
        toolsDirty.value = false;
      } catch (e) { toast(e.message, 'error'); }
    }
    function onTools(v) { disabled.value = v; toolsDirty.value = true; }
    async function saveTools() {
      try {
        await put('/api/me/tools', {disabled: disabled.value});
        toast('Tools saved', 'success');
        await loadTools();
      } catch (e) { toast(e.message, 'error'); }
    }

    // sandbox: the container scope (picked among the ones the role allows) and the download of the workspace backup
    const sandbox = ref(null);
    const chats = ref([]);
    const chosenChat = ref('');
    const backupNote = ref('');
    async function loadSandbox() {
      try {
        sandbox.value = await api('/api/me/sandbox');
        if (sandbox.value.downloadBackups) {
          chats.value = await api('/api/chat');
          if (!chosenChat.value && chats.value.length) chosenChat.value = chats.value[0].id || chats.value[0].chatId;
        }
      } catch (e) { toast(e.message, 'error'); }
    }
    async function pickScope(scope) {
      if (scope === sandbox.value.scope) return;
      if (!confirm('Changing the container scope drops your containers and keeps only your workspace (the files); '
        + 'installed packages and other container state are lost. Running commands are stopped, your workspace is backed up '
        + 'first and moved into the new layout (/workspace of a chat becomes /workspace/<chat>, or the reverse). Continue?')) return;
      try {
        const r = await put('/api/me/sandbox', {scope, confirmMigration: true});
        sandbox.value = r;
        const bad = Object.values(r.migration || {});
        if (bad.some(m => m.failed.length)) toast('Scope changed, but a workspace was not moved: its backup is kept, pick the scope again to retry', 'error');
        else if (bad.some(m => m.overQuota.length)) toast('Scope changed; a workspace is over its new maximum and must be reduced', 'error');
        else toast('Scope changed', 'success');
      } catch (e) { toast(e.message, 'error'); }
    }
    async function backupNow() {
      backupNote.value = '';
      try {
        const r = await post('/api/me/sandbox/backup', {chat: chosenChat.value});
        backupNote.value = r.message;
      } catch (e) { backupNote.value = e.message; }
    }
    const backupUrl = () => '/api/me/sandbox/backup?chat=' + encodeURIComponent(chosenChat.value);

    // connections: logins and tokens of REST APIs, MCP servers, providers and plugins (never shown here)
    const connections = ref(null);
    async function loadConnections() {
      try { connections.value = await api('/api/oauth'); } catch (e) { toast(e.message, 'error'); }
    }
    async function connect(c, shared = false) {
      await connectSource(c.source, shared);
      toast('Finish the login in the new tab, then refresh this list');
    }
    async function disconnect(c, shared = false) {
      try {
        await del('/api/oauth/' + encodeURIComponent(c.source) + (shared ? '?shared=true' : ''));
        await loadConnections();
      } catch (e) { toast(e.message, 'error'); }
    }
    const usd = v => v === null || v === undefined ? '' : '$' + Number(v).toFixed(2);
    const resets = iso => iso ? new Date(iso).toLocaleDateString() : '';
    const expires = s => s ? new Date(s * 1000).toLocaleString() : '';

    // one account of a plugin for every user: only an administrator connects it
    const shared = c => !!c.plugin && !c.perUser;
    const managed = c => shared(c) && props.me.role !== 'admin';

    // API keys of LLM providers and tokens of plugins: write-only, the key is cleared from the form once sent
    const keys = reactive({});
    const tests = reactive({});
    async function saveKey(c) {
      const key = (keys[c.source] || '').trim();
      if (!key) return;
      keys[c.source] = '';
      try {
        await put('/api/oauth/' + encodeURIComponent(c.source) + '/token' + (shared(c) ? '?shared=true' : ''), {key});
        toast(c.plugin ? 'Token saved' : 'Key saved', 'success');
        await loadConnections();
      } catch (e) { toast(e.message, 'error'); }
    }
    async function testKey(c) {
      tests[c.source] = 'testing...';
      try {
        const r = await post('/api/oauth/' + encodeURIComponent(c.source) + '/test');
        tests[c.source] = r.ok ? 'works' : (r.message || 'failed');
      } catch (e) { tests[c.source] = e.message; }
    }

    function select(t) {
      tab.value = t;
      if (t === 'connections') loadConnections();
      if (t === 'sandbox') loadSandbox();
      if (t === 'tools' && !catalog.value) loadTools();
    }
    function onKey(e) {
      const i = TABS.findIndex(t => t[0] === tab.value);
      const n = e.key === 'ArrowRight' ? i + 1 : e.key === 'ArrowLeft' ? i - 1 : null;
      if (n === null) return;
      select(TABS[(n + TABS.length) % TABS.length][0]);
      e.preventDefault();
    }
    return {sandbox, chats, chosenChat, backupNote, pickScope, backupNow, backupUrl, TABS, tab, select, onKey, pw, changePassword, catalog, disabled, toolsDirty, onTools, saveTools,
      connections, loadConnections, connect, disconnect, expires, usd, resets, keys, tests, shared, managed, saveKey, testKey,
      me: props.me};
  },
  template: `
  <section class="panel" aria-label="Settings">
    <div class="tabs" role="tablist" aria-label="Settings" @keydown="onKey">
      <button v-for="t in TABS" :key="t[0]" role="tab" class="tab" :class="{ active: tab === t[0] }"
              :aria-selected="tab === t[0]" :tabindex="tab === t[0] ? 0 : -1" @click="select(t[0])">{{ t[1] }}</button>
    </div>
    <div class="panel-body">
      <div v-if="tab === 'password' && me.source === 'oidc'" role="tabpanel">
        <p class="card narrow">You sign in through the identity provider; there is no password to change here.</p>
      </div>
      <div v-if="tab === 'password' && me.source !== 'oidc'" role="tabpanel">
        <form class="card narrow" @submit.prevent="changePassword">
          <label for="pw-current">Current password</label>
          <input id="pw-current" type="password" v-model="pw.current" autocomplete="current-password" required />
          <label for="pw-next">New password (at least 8 characters)</label>
          <input id="pw-next" type="password" v-model="pw.next" autocomplete="new-password" minlength="8" required />
          <label for="pw-repeat">Repeat the new password</label>
          <input id="pw-repeat" type="password" v-model="pw.repeat" autocomplete="new-password" required />
          <p v-if="pw.error" class="error" role="alert">{{ pw.error }}</p>
          <div class="row-actions"><button class="btn-primary" type="submit">Change password</button></div>
        </form>
      </div>

      <div v-if="tab === 'tools'" role="tabpanel">
        <p>Tools your role allows. Switch off the ones you do not want; it applies to all your chats from their next turn.
          Tools your role does not allow are not listed and cannot be switched on.</p>
        <template v-if="catalog">
          <ToolPicker :catalog="catalog" :model-value="disabled" mode="toggle" @update:model-value="onTools" />
          <div class="row-actions sticky-actions">
            <button class="btn-primary" :disabled="!toolsDirty" @click="saveTools">Save</button>
            <button class="btn-sm" :disabled="!toolsDirty" @click="loadTools">Discard</button>
          </div>
        </template>
        <div v-else class="spinner"></div>
      </div>

      <div v-if="tab === 'sandbox'" role="tabpanel">
        <template v-if="sandbox">
          <p v-if="!['docker-isolated', 'docker-open'].includes(sandbox.kind)" class="card narrow">Your role has no container sandbox.</p>
          <div v-else class="card narrow">
            <p>Your commands and files live in a container, one <b>per {{ sandbox.scope }}</b>.</p>
            <template v-if="sandbox.canChoose">
              <p class="muted">Your role lets you pick. <b>Per user</b> shares one container, its installed packages and caches, across
                all your chats; <b>per chat</b> isolates each chat. Changing it keeps only your workspace.</p>
              <div class="row-actions">
                <button v-for="s in sandbox.scopes" :key="s" class="btn-sm" :class="{'btn-primary': s === sandbox.scope}"
                        :disabled="s === sandbox.scope" @click="pickScope(s)">per {{ s }}</button>
              </div>
            </template>
            <p v-else class="muted">Your role allows only this one, so it is used automatically.</p>
            <template v-if="sandbox.downloadBackups">
              <h4>Workspace backup</h4>
              <p class="muted">Download the zip of the container workspace of a chat (a per-user container holds all your chats).
                Back up first to get the current files.</p>
              <label for="bk-chat">Chat</label>
              <select id="bk-chat" v-model="chosenChat">
                <option v-for="c in chats" :key="c.id || c.chatId" :value="c.id || c.chatId">{{ c.title || c.id || c.chatId }}</option>
              </select>
              <div class="row-actions">
                <button class="btn-sm" :disabled="!chosenChat" @click="backupNow">Back up now</button>
                <a class="btn-sm" :class="{disabled: !chosenChat}" :href="chosenChat ? backupUrl() : null" download>Download</a>
              </div>
              <p v-if="backupNote" class="muted" role="status">{{ backupNote }}</p>
            </template>
          </div>
        </template>
        <div v-else class="spinner"></div>
      </div>

      <div v-if="tab === 'connections'" role="tabpanel">
        <p>Your logins to the REST APIs, MCP servers and plugins that need one. Each call of your chats uses your own login.
          After connecting, resend your message or steer the chat with "retry".</p>
        <template v-if="connections">
          <table class="grid">
            <thead><tr><th>Source</th><th>State</th><th></th></tr></thead>
            <tbody>
              <tr v-for="c in connections.sources" :key="c.source">
                <td><template v-if="c.plugin">{{ c.label }} <small class="muted">plugin <code>{{ c.plugin }}</code></small></template>
                  <code v-else>{{ c.source }}</code></td>
                <td>
                  <span v-if="c.serviceAccount" class="muted">service account (no login)</span>
                  <template v-else>
                    <span v-if="c.connected">connected<span v-if="c.expiresAt" class="muted"> (expires {{ expires(c.expiresAt) }})</span></span>
                    <span v-else-if="c.usesSharedCredential" class="muted">using the shared account</span>
                    <span v-else class="muted">not connected</span>
                    <span v-if="c.provisioned" class="badge">key managed by the server</span>
                    <span v-if="c.provisioned && !c.connected" class="muted"> · no key yet: ask an administrator to sync</span>
                    <span v-if="c.budget" class="muted"> · spent {{ usd(c.budget.spent) }}<template v-if="c.budget.max !== null"> of {{ usd(c.budget.max) }} ({{ usd(c.budget.remaining) }} left<template v-if="c.budget.resetsAt">, resets {{ resets(c.budget.resetsAt) }}</template>)</template></span>
                    <span v-if="c.kind === 'token' && tests[c.source]" class="muted"> · {{ tests[c.source] }}</span>
                    <span v-if="!c.perUser" class="badge">shared</span>
                    <span v-if="c.perUser && !c.plugin && me.role === 'admin'" class="muted"> · shared login: {{ c.sharedConnected ? 'connected' : 'none' }}</span>
                  </template>
                </td>
                <td class="row-actions">
                  <span v-if="managed(c)" class="muted">connected by the administrator</span>
                  <template v-else-if="c.kind === 'token'">
                    <template v-if="c.canSetToken">
                      <input type="password" v-model="keys[c.source]" autocomplete="off" :placeholder="c.plugin ? 'Token' : 'API key'"
                        :aria-label="c.plugin ? 'Token for ' + c.label : 'API key for ' + c.source" @keyup.enter="saveKey(c)" />
                      <button class="btn-sm btn-primary" :disabled="!(keys[c.source] || '').trim()" @click="saveKey(c)">{{ c.connected ? 'Replace' : 'Save' }}</button>
                    </template>
                    <span v-else class="muted">{{ c.plugin ? 'you cannot set this token' : 'your role cannot set its own key' }}</span>
                    <button v-if="!c.plugin && (c.connected || c.usesSharedCredential)" class="btn-sm" @click="testKey(c)">Test</button>
                    <button v-if="c.connected" class="btn-danger" @click="disconnect(c, shared(c))">Remove</button>
                  </template>
                  <template v-else-if="!c.serviceAccount">
                    <button class="btn-sm btn-primary" @click="connect(c, !c.perUser)">{{ c.connected ? 'Reconnect' : 'Connect' }}</button>
                    <button v-if="c.connected" class="btn-danger" @click="disconnect(c, !c.perUser)">Disconnect</button>
                  </template>
                </td>
              </tr>
              <tr v-if="!connections.sources.length"><td colspan="3" class="empty">No source needs a login.</td></tr>
            </tbody>
          </table>
          <p class="muted">Tokens are kept in: {{ connections.store }}</p>
          <div class="row-actions"><button class="btn-sm" @click="loadConnections">Refresh</button></div>
        </template>
        <div v-else class="spinner"></div>
      </div>

      <div v-if="tab === 'plugins'" role="tabpanel">
        <p>Your own values of the plugin settings. They apply to all your chats from the next call.</p>
        <PluginLevelPanel base="/api/me/plugins" level="USER" empty="No plugin has a setting you can change." />
      </div>
    </div>
  </section>
`,
};

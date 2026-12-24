import {computed, onMounted, reactive, ref} from '../vendor/vue.esm-browser.prod.js';
import {api, del, post, put} from '../api.js';
import {toast} from '../store.js';
import RoleEditor from './RoleEditor.js';
import RoleMappingPanel from './RoleMappingPanel.js';
import ConfigPanel from './ConfigPanel.js';
import ProvidersPanel from './ProvidersPanel.js';
import LimitsPanel from './LimitsPanel.js';
import DockerHostsPanel from './DockerHostsPanel.js';
import SnapshotsPanel from './SnapshotsPanel.js';
import ImagesPanel from './ImagesPanel.js';
import SpendPanel from './SpendPanel.js';
import BackupPanel from './BackupPanel.js';
import SafetyPanel from './SafetyPanel.js';
import UsagePanel from './UsagePanel.js';
import FeedbackPanel from './FeedbackPanel.js';
import PluginsPanel from './PluginsPanel.js';
import PluginLevelPanel from './PluginLevelPanel.js';

const TABS = [['users', 'Users'], ['roles', 'Roles'], ['mapping', 'Role mapping'], ['config', 'Instructions and agents'], ['providers', 'Providers'], ['plugins', 'Plugins'], ['limits', 'Limits'], ['spend', 'Spend'], ['hosts', 'Docker hosts'], ['snapshots', 'Snapshots'], ['images', 'Images'], ['backup', 'Backup and maintenance'], ['safety', 'Safety'], ['usage', 'Usage'], ['feedback', 'Feedback']];
const enc = encodeURIComponent;

/**
 * Administration: users, roles (with everything they can be granted), identity provider role mapping. Admins only
 * (skills live in the Skills screen).
 */
export default {
  components: {RoleEditor, RoleMappingPanel, ConfigPanel, ProvidersPanel, LimitsPanel, DockerHostsPanel, SnapshotsPanel, ImagesPanel, SpendPanel, BackupPanel, SafetyPanel, UsagePanel, FeedbackPanel, PluginsPanel, PluginLevelPanel},
  props: {me: {type: Object, required: true}},
  setup(props) {
    const tab = ref('users');
    const users = ref([]);
    const roles = ref([]);
    const catalog = ref(null);

    const guard = fn => async (...a) => { try { return await fn(...a); } catch (e) { toast(e.message, 'error'); } };
    const hostNames = ref([]);   // the allowed docker hosts, for the per-user override
    const loadUsers = guard(async () => {
      users.value = await api('/api/admin/users');
      hostNames.value = ((await api('/api/admin/sandbox/docker-hosts')).hosts || []).map(h => h.name);
    });
    const setDockerHost = guard(async (u, name) => {
      try { await put('/api/admin/users/' + enc(u.id) + '/docker-host', {dockerHost: name || null}); } finally { await loadUsers(); }
    });
    const sandboxImages = ref([]);   // the allowed images, for the role editor
    const loadImages = guard(async () => { sandboxImages.value = (await api('/api/admin/sandbox/images')).images || []; });
    const loadRoles = guard(async () => { roles.value = await api('/api/admin/roles'); });
    const loadCatalog = guard(async () => { catalog.value = await api('/api/admin/catalog'); });
    const mappingEnabled = ref(false);
    const loadMapping = guard(async () => { mappingEnabled.value = (await api('/api/admin/auth/role-mapping')).enabled; });

    // users
    const nu = reactive({id: '', name: '', role: '', password: ''});
    const admins = computed(() => users.value.filter(u => u.role === 'admin').length);
    const createUser = guard(async () => {
      const made = await post('/api/admin/users', {...nu, id: nu.id.trim()});
      if (made && made.temporaryPassword) showTemp(nu.id, made.temporaryPassword);
      else toast('User ' + nu.id + ' created', 'success');
      Object.assign(nu, {id: '', name: '', password: ''});
      await loadUsers();
    });
    const setRole = guard(async (u, role) => {
      try { await put('/api/admin/users/' + enc(u.id), {role}); } finally { await loadUsers(); }
    });
    const rename = guard(async u => {
      const name = prompt('Display name of ' + u.id, u.name);
      if (name === null || !name.trim()) return;
      await put('/api/admin/users/' + enc(u.id), {name});
      await loadUsers();
    });
    const setEmail = guard(async u => {
      const email = prompt('Email of ' + u.id + ' (empty = none)', u.email);
      if (email === null) return;
      await put('/api/admin/users/' + enc(u.id), {email: email.trim()});
      await loadUsers();
    });
    const setExpiry = guard(async u => {
      const cur = u.expiresAt || '';
      const v = prompt('Expiry of ' + u.id + ' as an ISO date-time, e.g. 2027-01-31T12:00:00Z. At that moment the user and all their data (containers, volumes, backups) are removed. Empty = never.', cur);
      if (v === null) return;
      await put('/api/admin/users/' + enc(u.id), {expiresAt: v.trim() === '' ? null : v.trim()});
      await loadUsers();
    });
    const temp = ref(null);   // {id, password}: a one-time password, shown once
    const showTemp = (id, password) => { temp.value = {id, password}; };
    const unlock = guard(async u => {
      await post('/api/admin/users/' + enc(u.id) + '/unlock', {});
      toast('Sign-in unlocked for ' + u.id, 'success');
      await loadUsers();
    });
    const pwFor = ref(null);   // user id whose password row is open
    const pwValue = ref('');
    const setPassword = guard(async u => {
      const r = await post('/api/admin/users/' + enc(u.id) + '/password', pwValue.value ? {password: pwValue.value} : {});
      if (r && r.temporaryPassword) showTemp(u.id, r.temporaryPassword);
      else toast('Password set', 'success');
      pwFor.value = null; pwValue.value = '';
      await loadUsers();
    });
    // per-user override of the run limits (an empty field = the global value applies; the global one is the placeholder)
    const limFor = ref(null);      // user id whose limits row is open
    const limGlobal = ref(null);   // the effective global limits: {subAgentTimeoutSeconds, ..., turnExtension: {...}}, and the maximums
    const limForm = reactive({subAgentTimeoutSeconds: '', subAgentBatchTimeoutSeconds: '', turnExtensionEnabled: 'default',
      maxExtensions: '', maxTurnsPerExtension: '', budgetUsd: ''});
    const spendOf = ref(null);   // spend of the user whose limits row is open: {period, spendUsd, unpricedTurns, limitUsd, budgetPeriod}
    const limText = v => v === null || v === undefined ? '' : String(v);
    const limNum = v => v === '' || v === null ? null : Number(v);
    const openLimits = guard(async u => {
      if (limFor.value === u.id) { limFor.value = null; return; }
      const l = await api('/api/admin/config/limits');
      const t = l.turnExtension || {};
      const d = l.defaults;
      const pick = (stored, dflt) => stored === null || stored === undefined ? dflt : stored;
      limGlobal.value = {
        subAgentTimeoutSeconds: pick(l.subAgentTimeoutSeconds, d.subAgentTimeoutSeconds),
        subAgentBatchTimeoutSeconds: pick(l.subAgentBatchTimeoutSeconds, d.subAgentBatchTimeoutSeconds),
        enabled: pick(t.enabled, d.turnExtension.enabled),
        maxExtensions: pick(t.maxExtensions, d.turnExtension.maxExtensions),
        maxTurnsPerExtension: pick(t.maxTurnsPerExtension, d.turnExtension.maxTurnsPerExtension),
        maximums: l.maximums};
      const o = u.limits || {};
      Object.assign(limForm, {subAgentTimeoutSeconds: limText(o.subAgentTimeoutSeconds),
        subAgentBatchTimeoutSeconds: limText(o.subAgentBatchTimeoutSeconds),
        turnExtensionEnabled: o.turnExtensionEnabled === true ? 'on' : o.turnExtensionEnabled === false ? 'off' : 'default',
        maxExtensions: limText(o.maxExtensions), maxTurnsPerExtension: limText(o.maxTurnsPerExtension),
        budgetUsd: limText(o.budgetUsd)});
      await loadSpendOf(u);
      limFor.value = u.id;
    });
    // the user's spend in the period of their budget (this month when the role has none), read only
    const loadSpendOf = async u => {
      spendOf.value = null;
      try {
        let t = await api('/api/admin/spend?period=month');
        let row = t.users.find(r => r.id === u.id);
        if (row && row.budgetPeriod && row.budgetPeriod !== 'month') {
          t = await api('/api/admin/spend?period=' + enc(row.budgetPeriod));
          row = t.users.find(r => r.id === u.id);
        }
        if (row) spendOf.value = {period: t.period, spendUsd: row.spendUsd, unpricedTurns: row.unpricedTurns,
          limitUsd: row.limitUsd, budgetPeriod: row.budgetPeriod};
      } catch (e) { /* the spend is informational */ }
    };
    const resetSpend = guard(async u => {
      if (!spendOf.value || !confirm('Reset the spend of ' + u.id + ' for ' + spendOf.value.period + '? This cannot be undone.')) return;
      await post('/api/admin/users/' + enc(u.id) + '/spend/reset', {period: spendOf.value.period});
      toast('Spend of ' + u.id + ' reset', 'success');
      await loadSpendOf(u);
    });
    const saveLimits = guard(async u => {
      await put('/api/admin/users/' + enc(u.id) + '/limits', {
        subAgentTimeoutSeconds: limNum(limForm.subAgentTimeoutSeconds),
        subAgentBatchTimeoutSeconds: limNum(limForm.subAgentBatchTimeoutSeconds),
        turnExtensionEnabled: limForm.turnExtensionEnabled === 'on' ? true : limForm.turnExtensionEnabled === 'off' ? false : null,
        maxExtensions: limNum(limForm.maxExtensions), maxTurnsPerExtension: limNum(limForm.maxTurnsPerExtension),
        budgetUsd: limNum(limForm.budgetUsd)});
      toast('Limits of ' + u.id + ' saved; they apply from the next run', 'success');
      limFor.value = null;
      await loadUsers();
    });
    const hasLimits = u => !!u.limits && Object.keys(u.limits).length > 0;
    const removeUser = guard(async u => {
      if (!confirm('Delete user ' + u.id + '? Everything they own goes with them: chats and history, files, skills, tokens, sandbox data. Audit records stay. Export their data first if needed.')) return;
      await del('/api/admin/users/' + enc(u.id));
      await loadUsers();
    });
    const lastAdmin = u => u.role === 'admin' && admins.value <= 1;

    // roles
    const current = ref(null);   // selected role name
    const roleTab = ref('role');  // role | plugins: what is edited of the selected role
    const newRole = ref('');
    const selectedRole = computed(() => roles.value.find(r => r.name === current.value) || null);
    const pick = name => { current.value = name; if (!catalog.value) loadCatalog(); };
    const createRole = guard(async () => {
      const name = newRole.value.trim();
      await post('/api/admin/roles', {name, tools: [], readOnly: false, approval: 'ask'});
      newRole.value = '';
      await loadRoles();
      pick(name);
    });
    const saveRole = guard(async body => {
      const saved = await put('/api/admin/roles/' + enc(current.value), body);
      const m = saved && saved.migration ? Object.entries(saved.migration) : [];
      const failed = m.filter(([, r]) => r.failed.length), over = m.filter(([, r]) => r.overQuota.length);
      if (failed.length) {
        toast('Role saved, but the workspace of ' + failed.map(([u, r]) => u + ' (' + r.failed.join('; ') + ')').join(', ')
          + ' was not moved: its backup is kept; save again to retry.', 'error');
      } else if (over.length) {
        toast('Role saved; workspaces moved. Over the new maximum, to be reduced: ' + over.map(([u]) => u).join(', '), 'error');
      } else {
        toast(m.length ? 'Role saved; workspaces moved for ' + m.length + ' user(s)' : 'Role saved', 'success');
      }
      await loadRoles();
    });
    const deleteRole = guard(async () => {
      if (!confirm('Delete role ' + current.value + '?')) return;
      await del('/api/admin/roles/' + enc(current.value));
      current.value = null;
      await loadRoles();
    });

    function select(t) {
      tab.value = t;
      if (t === 'users') { loadUsers(); loadRoles(); }
      if (t === 'roles') { loadRoles(); loadCatalog(); loadMapping(); loadImages(); }
    }
    function onKey(e) {
      const i = TABS.findIndex(t => t[0] === tab.value);
      const n = e.key === 'ArrowRight' ? i + 1 : e.key === 'ArrowLeft' ? i - 1 : null;
      if (n === null) return;
      select(TABS[(n + TABS.length) % TABS.length][0]);
      e.preventDefault();
    }
    onMounted(() => select('users'));

    return {enc, sandboxImages, hostNames, setDockerHost, TABS, tab, select, onKey, users, roles, catalog, nu, createUser, setRole, rename, setEmail, setExpiry,
      pwFor, pwValue, setPassword, limFor, limGlobal, limForm, openLimits, saveLimits, spendOf, resetSpend, hasLimits, temp, unlock, removeUser, lastAdmin, current, roleTab, newRole, selectedRole, pick, createRole, saveRole,
      deleteRole, mappingEnabled, loadMapping};
  },
  template: `
  <section class="panel" aria-label="Administration">
    <div class="tabs" role="tablist" aria-label="Administration" @keydown="onKey">
      <button v-for="t in TABS" :key="t[0]" role="tab" class="tab" :class="{ active: tab === t[0] }"
              :aria-selected="tab === t[0]" :tabindex="tab === t[0] ? 0 : -1" @click="select(t[0])">{{ t[1] }}</button>
    </div>
    <div class="panel-body">

      <div v-if="tab === 'users'" role="tabpanel">
        <p v-if="temp" class="banner banner-info" role="status">One-time password of <code>{{ temp.id }}</code>:
          <code>{{ temp.password }}</code> (shown once; the user must change it at the first sign-in)
          <button class="btn-sm" @click="temp = null">Dismiss</button></p>
        <table class="grid">
          <thead><tr><th>Login</th><th>Name</th><th>Email</th><th>Role</th><th>Expires</th><th>Sign-in</th><th>Own skills</th><th></th></tr></thead>
          <tbody>
            <template v-for="u in users" :key="u.id">
              <tr>
                <td><code>{{ u.id }}</code></td>
                <td>{{ u.name }} <button class="copy-btn" @click="rename(u)" :aria-label="'Rename ' + u.id">✎</button></td>
                <td>{{ u.email }} <button class="copy-btn" @click="setEmail(u)" :aria-label="'Email of ' + u.id">✎</button></td>
                <td>
                  <select :value="u.role" @change="setRole(u, $event.target.value)" :disabled="lastAdmin(u)"
                          :title="lastAdmin(u) ? 'The last admin keeps the admin role' : ''" :aria-label="'Role of ' + u.id">
                    <option v-for="r in roles" :key="r.name" :value="r.name">{{ r.name }}</option>
                  </select>
                  <span v-if="u.roleManagedByIdp" class="badge"
                        title="Set from the identity provider groups at each sign-in: a change here is overwritten at the next sign-in">managed by IdP</span>
                </td>
                <td>{{ u.expiresAt || 'never' }} <button class="copy-btn" @click="setExpiry(u)" :aria-label="'Expiry of ' + u.id">✎</button></td>
                <td><span v-if="u.source === 'oidc'" class="badge">OIDC</span><span v-else-if="u.defaultPassword" class="badge warn">default</span><span v-else class="badge">password</span></td>
                <td>{{ u.ownSkills }}
                  <small v-if="u.disabledTools.length" class="muted" :title="u.disabledTools.join(', ')">
                    · {{ u.disabledTools.length }} tool(s) off</small>
                  <small v-if="u.disabledSkills.length" class="muted" :title="u.disabledSkills.join(', ')">
                    · {{ u.disabledSkills.length }} skill(s) off</small></td>
                <td class="row-actions">
                  <button v-if="u.lockedFor > 0" class="btn-sm" @click="unlock(u)"
                          :title="'Locked after failed sign-ins for ' + Math.ceil(u.lockedFor / 60) + ' more minute(s)'">Unlock</button>
                  <button class="btn-sm" @click="openLimits(u)" :aria-expanded="limFor === u.id"
                          :title="hasLimits(u) ? 'This user has their own limits' : 'The global limits apply'">Limits<span v-if="hasLimits(u)" class="badge">own</span></button>
                  <select v-if="hostNames.length" :value="u.dockerHost || ''" @change="setDockerHost(u, $event.target.value)"
                          :aria-label="'Docker host of ' + u.id" title="Docker host of this user's sandbox containers (admin only)">
                    <option value="">docker host: main</option>
                    <option v-for="n in hostNames" :key="n" :value="n">docker host: {{ n }}</option>
                  </select>
                  <button v-if="u.source !== 'oidc'" class="btn-sm" @click="pwFor = pwFor === u.id ? null : u.id; pwValue = ''">Password</button>
                  <a class="btn-sm" :href="'api/admin/users/' + enc(u.id) + '/export'" download
                     title="Download a zip of this user's data (chats, files, skills, plugin storage, ...)">Export data</a>
                  <button class="btn-danger" @click="removeUser(u)" :disabled="u.id === me.id || lastAdmin(u)"
                          :title="u.id === me.id ? 'You cannot delete your own account' : ''">Delete</button>
                </td>
              </tr>
              <tr v-if="limFor === u.id && limGlobal" class="subrow">
                <td colspan="7">
                  <form class="inline-form" @submit.prevent="saveLimits(u)">
                    <p class="muted small">Limits of <code>{{ u.id }}</code>. An empty field uses the global value (shown as the placeholder).</p>
                    <input type="number" min="1" :max="limGlobal.maximums.timeoutSeconds" step="1" v-model="limForm.subAgentTimeoutSeconds"
                           :placeholder="'sub-agent timeout s: ' + limGlobal.subAgentTimeoutSeconds" :aria-label="'Sub-agent timeout of ' + u.id" />
                    <input type="number" min="1" :max="limGlobal.maximums.timeoutSeconds" step="1" v-model="limForm.subAgentBatchTimeoutSeconds"
                           :placeholder="'task call timeout s: ' + limGlobal.subAgentBatchTimeoutSeconds" :aria-label="'Task call timeout of ' + u.id" />
                    <select v-model="limForm.turnExtensionEnabled" :aria-label="'Extra turns on request for ' + u.id">
                      <option value="default">extra turns: global ({{ limGlobal.enabled ? 'on' : 'off' }})</option>
                      <option value="on">extra turns: on</option>
                      <option value="off">extra turns: off</option>
                    </select>
                    <input type="number" min="1" :max="limGlobal.maximums.maxExtensions" step="1" v-model="limForm.maxExtensions"
                           :placeholder="'extensions per run: ' + limGlobal.maxExtensions" :aria-label="'Extensions per run of ' + u.id" />
                    <input type="number" min="1" :max="limGlobal.maximums.maxTurnsPerExtension" step="1" v-model="limForm.maxTurnsPerExtension"
                           :placeholder="'turns per extension: ' + limGlobal.maxTurnsPerExtension" :aria-label="'Turns per extension of ' + u.id" />
                    <input type="number" min="0.000001" step="any" v-model="limForm.budgetUsd"
                           placeholder="cost budget USD: the role's" :aria-label="'Cost budget of ' + u.id"
                           title="This user's allowance per period, in place of the role's limit (the period and action stay the role's)" />
                    <button type="submit">Save limits</button>
                    <span v-if="spendOf" class="muted small" role="status">Spend this {{ spendOf.budgetPeriod || 'month' }} ({{ spendOf.period }}):
                      <b>\${{ spendOf.spendUsd.toFixed(4) }}</b><template v-if="spendOf.limitUsd !== null"> of \${{ spendOf.limitUsd }}</template><template v-if="spendOf.unpricedTurns"> (partial, {{ spendOf.unpricedTurns }} turn(s) unpriced)</template>
                      <button type="button" class="btn-sm" :disabled="!spendOf.spendUsd" @click="resetSpend(u)">Reset spend</button></span>
                  </form>
                </td>
              </tr>
              <tr v-if="pwFor === u.id" class="subrow">
                <td colspan="7">
                  <form class="inline-form" @submit.prevent="setPassword(u)">
                    <input type="password" v-model="pwValue" placeholder="New password; empty = generate a one-time password"
                           autocomplete="new-password" :aria-label="'New password of ' + u.id" />
                    <button type="submit">{{ pwValue ? 'Set password' : 'Generate one-time password' }}</button>
                  </form>
                </td>
              </tr>
            </template>
          </tbody>
        </table>
        <form class="card new-user" @submit.prevent="createUser">
          <h3>New user</h3>
          <div class="form-row">
            <div class="field"><label for="nu-id">Login</label>
              <input id="nu-id" type="text" v-model="nu.id" pattern="[a-z0-9_\\-]{1,64}" required /></div>
            <div class="field"><label for="nu-name">Name</label>
              <input id="nu-name" type="text" v-model="nu.name" /></div>
            <div class="field"><label for="nu-email">Email</label>
              <input id="nu-email" type="email" v-model="nu.email" placeholder="links an identity provider account" /></div>
            <div class="field"><label for="nu-role">Role</label>
              <select id="nu-role" v-model="nu.role" required>
                <option v-for="r in roles" :key="r.name" :value="r.name">{{ r.name }}</option>
              </select></div>
            <div class="field"><label for="nu-pw">Password</label>
              <input id="nu-pw" type="password" v-model="nu.password" placeholder="empty = generate a one-time password"
                     autocomplete="new-password" /></div>
            <button class="btn-primary" type="submit" :disabled="!nu.id || !nu.role">Create</button>
          </div>
          <p class="muted small">Without a password a one-time one is generated and shown once; the user must change it at the first sign-in.</p>
        </form>
      </div>

      <div v-if="tab === 'roles'" role="tabpanel" class="roles-layout">
        <aside class="role-list">
          <button v-for="r in roles" :key="r.name" class="role-item" :class="{ active: current === r.name }"
                  @click="pick(r.name)">
            <code>{{ r.name }}</code> <small class="muted">{{ r.users }}</small>
            <span v-if="r.fixed" class="badge">fixed</span>
            <span v-if="r.approval === 'whitelist'" class="badge" title="The granted tools run without asking">whitelist</span>
            <span v-if="r.unattended" class="badge" title="Nobody answers this role's questions">unattended</span>
            <span v-if="Object.values(r.toolPermissions || {}).includes('allow')" class="badge"
                  title="Has tools that run without a question">allow: {{ Object.values(r.toolPermissions).filter(d => d === 'allow').length }}</span>
          </button>
          <form class="inline-form" @submit.prevent="createRole">
            <input type="text" v-model="newRole" placeholder="new role" pattern="[a-z0-9_\\-]{1,64}" aria-label="New role name" />
            <button type="submit" :disabled="!newRole.trim()">Add</button>
          </form>
        </aside>
        <div class="role-main">
          <div v-if="selectedRole" class="row-actions role-tabs" role="group" :aria-label="'Settings of the role ' + current">
            <button type="button" class="btn-sm" :aria-pressed="roleTab === 'role'" :class="{ 'btn-primary': roleTab === 'role' }" @click="roleTab = 'role'">Role</button>
            <button type="button" class="btn-sm" :aria-pressed="roleTab === 'plugins'" :class="{ 'btn-primary': roleTab === 'plugins' }" @click="roleTab = 'plugins'">Plugins</button>
          </div>
          <template v-if="selectedRole && roleTab === 'plugins'">
            <p>The plugin settings of the users of the role <code>{{ current }}</code>. They win over the values for everybody
              (Plugins tab) and apply from the next call.</p>
            <PluginLevelPanel :base="'/api/admin/roles/' + enc(current) + '/plugins'" level="ROLE"
                              empty="No plugin has a setting for roles." />
          </template>
          <RoleEditor v-if="selectedRole && catalog" v-show="roleTab === 'role'" :role="selectedRole" :catalog="catalog"
                      :mapping-enabled="mappingEnabled" :images="sandboxImages" @save="saveRole" @delete="deleteRole" />
          <p v-else-if="selectedRole && roleTab === 'role'" class="spinner"></p>
          <p v-else-if="!selectedRole" class="empty">Select a role.</p>
        </div>
      </div>

      <div v-if="tab === 'mapping'" role="tabpanel">
        <RoleMappingPanel @changed="loadMapping" />
      </div>
      <div v-if="tab === 'config'" role="tabpanel">
        <ConfigPanel />
      </div>
      <div v-if="tab === 'providers'" role="tabpanel">
        <ProvidersPanel />
      </div>
      <div v-if="tab === 'plugins'" role="tabpanel">
        <PluginsPanel />
      </div>
      <div v-if="tab === 'hosts'" role="tabpanel">
        <DockerHostsPanel @changed="loadUsers" />
      </div>
      <div v-if="tab === 'snapshots'" role="tabpanel">
        <SnapshotsPanel />
      </div>
      <div v-if="tab === 'images'" role="tabpanel">
        <ImagesPanel @changed="loadRoles" />
      </div>
      <div v-if="tab === 'limits'" role="tabpanel">
        <LimitsPanel />
      </div>
      <div v-if="tab === 'backup'" role="tabpanel">
        <BackupPanel />
      </div>
      <div v-if="tab === 'safety'" role="tabpanel">
        <SafetyPanel />
      </div>
      <div v-if="tab === 'usage'" role="tabpanel">
        <UsagePanel />
      </div>
      <div v-if="tab === 'feedback'" role="tabpanel">
        <FeedbackPanel />
      </div>
      <div v-if="tab === 'spend'" role="tabpanel">
        <SpendPanel />
      </div>
    </div>
  </section>
`,
};

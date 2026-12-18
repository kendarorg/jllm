import {reactive, watch} from '../vendor/vue.esm-browser.prod.js';
import ToolPicker from './ToolPicker.js';

/**
 * Edits one role: sandbox, read-only flag, approval, sign-in mapping (identity provider groups), granted tools / MCP
 * servers / REST APIs. The admin role's tools are fixed.
 */
const MODES = ['default', 'plan', 'edit', 'auto'];
// the keys of the role setting 'limits' and their labels (0 = no limit)
const RATE_LIMITS = [['requestsPerMinute', 'Requests / minute'], ['runsPerHour', 'Runs / hour'],
  ['concurrentRuns', 'Runs at once'], ['toolCallsPerDay', 'Tool calls / day'],
  ['sandboxMinutesPerDay', 'Sandbox minutes / day'], ['uploadBytesPerDay', 'Upload bytes / day'], ['chats', 'Chats (total)']];
/** Tools that ask the user a question: an unattended role cannot grant them (the server enforces it too). */
const QUESTION_TOOLS = ['ask_user', 'ask_user_question'];

export default {
  components: {ToolPicker},
  props: {
    role: {type: Object, required: true},     // {name, tools, readOnly, approval, unattended, sandbox, fixed, users}
    catalog: {type: Object, required: true},
    images: {type: Array, default: () => []},      // the admin's allowed images: {name, image, mode, pinned}
    mappingEnabled: {type: Boolean, default: false},   // whether the identity provider role mapping is on
  },
  emits: ['save', 'delete'],
  setup(props, {emit}) {
    const form = reactive({tools: [], readOnly: false, approval: 'ask', perms: [], dirty: false,
      sandbox: {kind: 'none', scope: '', scopes: [], downloadBackups: false, network: '', localFallback: false, images: [], defaultImage: '',
        memory: '', cpus: '', pidsLimit: '', idleMinutes: '', action: '', retentionDays: '', maxWorkspaceMb: '', maxImageMb: '', keepImages: ''},
      idpGroups: '', idpPriority: 100,
      modes: [...MODES], unattended: false, scopedInstructions: false, ownProviderKeys: true, runCommands: false,
      budget: {limit: '', period: 'month', warn: 80, action: 'block', unpriced: 0},
      llm: {maxBudget: '', budgetDuration: '', rpm: '', tpm: '', models: '', teamId: ''},
      rawSettings: '', rawEdited: false});
    watch(() => props.role, r => {
      form.tools = [...r.tools];
      form.readOnly = r.readOnly;
      form.approval = r.approval;
      const sb = r.sandbox || {};
      const lim = sb.limits || {}, cl = sb.cleanup || {};
      const mb = b => b === undefined || b === null ? '' : Math.round(b / 1048576);
      const str = v => v === undefined || v === null ? '' : v;
      form.sandbox = {kind: sb.kind || 'none', scope: sb.scope || '', scopes: sb.scopes && sb.scopes.length ? [...sb.scopes] : (sb.scope ? [sb.scope] : []),
        downloadBackups: !!sb.downloadBackups, network: sb.network || '', localFallback: !!sb.localFallback,
        images: [...(sb.images || [])], defaultImage: sb.defaultImage || '',
        memory: str(lim.memory), cpus: str(lim.cpus), pidsLimit: str(lim.pidsLimit),
        idleMinutes: str(cl.idleMinutes), action: str(cl.action), retentionDays: str(cl.retentionDays),
        maxWorkspaceMb: mb(cl.maxWorkspaceBytes), maxImageMb: mb(cl.maxImageBytes), keepImages: str(cl.keepImages)};
      form.perms = Object.entries(r.toolPermissions || {}).map(([pattern, decision]) => ({pattern, decision}));
      const idp = (r.settings || {}).idp || {};
      form.idpGroups = (idp.groups || []).join('\n');
      form.idpPriority = idp.priority ?? 100;
      const allowed = (r.settings || {})['allowed-modes'];
      form.modes = Array.isArray(allowed) && allowed.length ? [...allowed] : [...MODES];
      form.unattended = !!r.unattended;
      form.scopedInstructions = !!(r.settings || {})['scoped-instructions'];
      form.ownProviderKeys = (r.settings || {})['own-provider-keys'] !== false;
      form.runCommands = (r.settings || {})['run-commands'] === true;
      const cb = (r.settings || {})['cost-budget'];
      form.budget = cb ? {limit: cb.limitUsd, period: cb.period || 'month', warn: cb.warnAtPercent ?? 80, action: cb.action || 'block',
          unpriced: cb.unpricedTurnUsd ?? 0, blockUnpriced: cb.blockUnpriced === true}
        : {limit: '', period: 'month', warn: 80, action: 'block', unpriced: 0, blockUnpriced: false};
      const ll = (r.settings || {}).litellm || {};
      const t = v => v === undefined || v === null ? '' : v;
      form.llm = {maxBudget: t(ll.max_budget), budgetDuration: t(ll.budget_duration), rpm: t(ll.rpm_limit), tpm: t(ll.tpm_limit),
        models: (ll.models || []).join(', '), teamId: t(ll.team_id)};
      const rl = (r.settings || {}).limits || {};
      form.limits = {};
      for (const [key] of RATE_LIMITS) form.limits[key] = rl[key] ? rl[key] : '';
      form.rawSettings = JSON.stringify(r.settings || {}, null, 2);
      form.rawEdited = false;
      form.dirty = false;
    }, {immediate: true});
    const touch = () => { form.dirty = true; };
    // the images of the mode the kind needs: isolated for docker-isolated, exposed for docker-open
    const kindImages = () => props.images.filter(i => i.mode === (form.sandbox.kind === 'docker-open' ? 'exposed' : 'isolated'));
    const onKind = () => { form.sandbox.images = form.sandbox.images.filter(n => kindImages().some(i => i.name === n)); touch(); };
    const unpinned = () => form.sandbox.images.some(n => props.images.some(i => i.name === n && !i.pinned));
    // an unattended role must be a whitelist: leaving the whitelist clears the flag, the server refuses the rest
    const onApproval = () => { if (form.approval !== 'whitelist') form.unattended = false; touch(); };
    const globMatch = (pattern, name) => new RegExp('^' + pattern.split('*')
      .map(s => s.replace(/[.+?^${}()|[\]\\]/g, '\\$&')).join('.*') + '$').test(name);
    const asksQuestions = () => form.tools.some(t => QUESTION_TOOLS.some(q => globMatch(t, q)));
    const onTools = v => { form.tools = v; touch(); };
    const addPerm = () => { form.perms.push({pattern: '', decision: 'allow'}); touch(); };
    const removePerm = i => { form.perms.splice(i, 1); touch(); };
    const idpSettings = () => {
      if (form.rawEdited) return JSON.parse(form.rawSettings); // the raw editor wins; the server validates every feature
      const settings = {...(props.role.settings || {})};
      const groups = form.idpGroups.split(/[\n,]+/).map(g => g.trim()).filter(g => g);
      if (groups.length) settings.idp = {groups, priority: Number.isInteger(form.idpPriority) ? form.idpPriority : 100};
      else delete settings.idp;
      // all four modes = no limit: the setting is removed; the server refuses an empty list
      if (form.modes.length < MODES.length) settings['allowed-modes'] = MODES.filter(m => form.modes.includes(m));
      else delete settings['allowed-modes'];
      if (form.scopedInstructions) settings['scoped-instructions'] = true; else delete settings['scoped-instructions'];
      if (!form.ownProviderKeys) settings['own-provider-keys'] = false; else delete settings['own-provider-keys'];
      if (form.runCommands) settings['run-commands'] = true; else delete settings['run-commands'];
      // an empty limit = no budget (the server validates the rest: limit > 0, whole warn share 1..100)
      if (form.budget.limit === '' || form.budget.limit === null) delete settings['cost-budget'];
      else settings['cost-budget'] = {limitUsd: Number(form.budget.limit), period: form.budget.period,
        warnAtPercent: Number(form.budget.warn), action: form.budget.action,
        unpricedTurnUsd: form.budget.unpriced === '' || form.budget.unpriced === null ? 0 : Number(form.budget.unpriced),
        blockUnpriced: !!form.budget.blockUnpriced};
      // Model limits enforced by the LiteLLM proxy; all empty = the configured defaults apply
      const l = form.llm, n = v => v === '' || v === null || v === undefined ? null : Number(v);
      const limits = {};
      if (n(l.maxBudget) !== null) limits.max_budget = n(l.maxBudget);
      if (String(l.budgetDuration).trim()) limits.budget_duration = String(l.budgetDuration).trim();
      if (n(l.rpm) !== null) limits.rpm_limit = n(l.rpm);
      if (n(l.tpm) !== null) limits.tpm_limit = n(l.tpm);
      const models = String(l.models).split(',').map(m => m.trim()).filter(m => m);
      if (models.length) limits.models = models;
      if (String(l.teamId).trim()) limits.team_id = String(l.teamId).trim();
      if (Object.keys(limits).length) settings.litellm = limits; else delete settings.litellm;
      // Limits per user (counted by this server); empty or 0 = no limit
      const rate = {};
      for (const [key] of RATE_LIMITS) if (n(form.limits[key]) > 0) rate[key] = n(form.limits[key]);
      if (Object.keys(rate).length) settings.limits = rate; else delete settings.limits;
      return settings;
    };
    // empty = the server default; numbers are sent as numbers, sizes as MB converted to bytes
    const num = v => v === '' || v === null || v === undefined ? null : Number(v);
    const bytes = v => num(v) === null ? null : Math.round(num(v) * 1048576);
    const sandboxBody = () => {
      const sb = form.sandbox;
      const body = {kind: sb.kind, scope: sb.scope || null, network: sb.network || null, localFallback: !!sb.localFallback};
      if (sb.kind === 'docker-isolated' || sb.kind === 'docker-open') {
        // one allowed scope is chosen automatically; several: each user picks, the default is what they get until then
        body.scopes = sb.scopes.length > 1 ? [...sb.scopes] : [];
        body.scope = sb.scopes.length === 1 ? sb.scopes[0] : sb.scopes.length > 1 ? (sb.scopes.includes(sb.scope) ? sb.scope : sb.scopes[0]) : null;
        body.downloadBackups = !!sb.downloadBackups;
        body.images = form.sandbox.images;
        body.defaultImage = form.sandbox.images.length > 1 ? form.sandbox.defaultImage || null
          : form.sandbox.images[0] || null;
        body.limits = {memory: sb.memory.trim() || null, cpus: String(sb.cpus).trim() || null, pidsLimit: num(sb.pidsLimit)};
        body.cleanup = {idleMinutes: num(sb.idleMinutes), action: sb.action || null, retentionDays: num(sb.retentionDays),
          maxWorkspaceBytes: bytes(sb.maxWorkspaceMb), maxImageBytes: bytes(sb.maxImageMb), keepImages: num(sb.keepImages)};
      }
      return body;
    };
    const dockerKind = k => k === 'docker-isolated' || k === 'docker-open';
    const onScopes = () => {
      if (!form.sandbox.scopes.includes(form.sandbox.scope)) form.sandbox.scope = form.sandbox.scopes[0] || '';
      touch();
    };
    // the scopes users end up in under the stored role and under the form: a change moves workspaces and drops containers
    const scopeWarning = () => {
      const old = props.role.sandbox || {};
      if (!dockerKind(old.kind) || !dockerKind(form.sandbox.kind) || !props.role.users) return false;
      const body = sandboxBody();
      return (old.scope || '') !== (body.scope || '') || ((old.scopes || []).length > 1) !== ((body.scopes || []).length > 1);
    };
    const save = () => {
      try { idpSettings(); } catch (e) { window.alert('The settings JSON is not valid: ' + e.message); return; }
      const sandbox = sandboxBody();
      if (scopeWarning()) {
        const ok = window.confirm('Changing the container scope drops the containers of the ' + props.role.users
          + ' user(s) of this role and keeps only their workspace (the files); installed packages and other container state '
          + 'are lost. Running commands are stopped, every workspace is backed up first and moved into the new layout '
          + '(/workspace of a chat becomes /workspace/<chat> of the user, or the reverse). A workspace over the new '
          + 'maximum is migrated anyway and must then be reduced. Continue?');
        if (!ok) return;
        sandbox.confirmMigration = true;
      }
      emitSave(sandbox);
    };
    const emitSave = sandbox => emit('save', {
      tools: form.tools, readOnly: form.readOnly, approval: form.approval, unattended: form.unattended,
      settings: idpSettings(),
      sandbox,
      toolPermissions: Object.fromEntries(form.perms.filter(p => p.pattern.trim()).map(p => [p.pattern.trim(), p.decision])),
    });
    return {MODES, RATE_LIMITS, onScopes, kindImages, onKind, unpinned, form, touch, onApproval, asksQuestions, onTools, addPerm, removePerm, save, emit};
  },
  template: `
  <div class="role-editor">
    <h3>Role <code>{{ role.name }}</code> <small class="muted">· {{ role.users }} user(s)</small></h3>
    <p v-if="role.fixed" class="banner banner-info">The admin role always has every tool; only its approval can be set.</p>
    <div class="form-row">
      <label class="tp-check"><input type="checkbox" v-model="form.readOnly" :disabled="role.fixed" @change="touch" />
        Read-only tools only</label>
      <div class="field-sm">
        <label for="role-approval">Approval</label>
        <select id="role-approval" v-model="form.approval" @change="onApproval">
          <option value="ask">ask (harness policy)</option>
          <option value="always">always ask (no mode waives a question)</option>
          <option value="off">off (no prompts)</option>
          <option value="whitelist" :disabled="role.fixed">whitelist (the granted tools run without asking)</option>
        </select>
      </div>
    </div>
    <fieldset class="role-sandbox">
      <legend>Sandbox</legend>
      <p class="muted">Where this role's users get files and a shell. <b>none</b>: no file tools and no <code>bash</code>;
        every attempt fails with an error. <b>shared local</b>: processes on the server machine in the chat directory with a minimal
        environment, confined with bubblewrap on Linux (no network unless granted); on Windows and macOS <b>not confined</b>
        (testing only). <b>docker isolated</b>: a hardened container (no network unless granted, resource limits).
        <b>docker open</b>: a standard container with network. Files and <code>bash</code> run inside the container.</p>
      <div class="form-row">
        <div class="field-sm">
          <label for="role-sandbox-kind">Kind</label>
          <select id="role-sandbox-kind" v-model="form.sandbox.kind" @change="onKind">
            <option value="none">none (default)</option>
            <option value="shared-local">shared local (confined on Linux)</option>
            <option value="docker-isolated">docker isolated (hardened)</option>
            <option value="docker-open">docker open (standard)</option>
          </select>
        </div>
        <template v-if="form.sandbox.kind === 'docker-isolated' || form.sandbox.kind === 'docker-open'">
          <div class="field-sm">
            <label>Allowed containers</label>
            <label class="tp-check"><input type="checkbox" value="chat" v-model="form.sandbox.scopes" @change="onScopes"> one per chat</label>
            <label class="tp-check"><input type="checkbox" value="user" v-model="form.sandbox.scopes" @change="onScopes"> one per user</label>
          </div>
          <div class="field-sm" v-if="form.sandbox.scopes.length > 1">
            <label for="role-sandbox-scope">Default until the user picks</label>
            <select id="role-sandbox-scope" v-model="form.sandbox.scope" @change="touch">
              <option v-for="s in form.sandbox.scopes" :key="s" :value="s">{{ s === 'chat' ? 'per chat' : 'per user' }}</option>
            </select>
          </div>
        </template>
        <div v-if="form.sandbox.kind === 'docker-isolated' || form.sandbox.kind === 'shared-local'" class="field-sm">
          <label for="role-sandbox-network">Network</label>
          <select id="role-sandbox-network" v-model="form.sandbox.network" @change="touch">
            <option value="">server default (none)</option>
            <option value="none">none</option>
            <option value="default">allow network</option>
          </select>
        </div>
      </div>
      <p v-if="form.sandbox.kind === 'docker-isolated' || form.sandbox.kind === 'docker-open'" class="field-sm">
        <label><input type="checkbox" v-model="form.sandbox.localFallback" @change="touch"> When docker is unavailable,
          continue in a shared-local sandbox (never as a full host shell)</label></p>
      <template v-if="form.sandbox.kind === 'docker-isolated' || form.sandbox.kind === 'docker-open'">
        <p class="muted small">Images. Pick the allowed images (Images tab) this role may use; chats get the default. With none
          picked the server's default image applies. Users cannot switch image.</p>
        <div class="form-row">
          <div class="field-sm"><label for="role-sb-images">Allowed images</label>
            <select id="role-sb-images" multiple v-model="form.sandbox.images" @change="touch">
              <option v-for="i in kindImages()" :key="i.name" :value="i.name">{{ i.name }} ({{ i.image }}{{ i.pinned ? '' : ', no digest' }})</option>
            </select></div>
          <div class="field-sm" v-if="form.sandbox.images.length > 1"><label for="role-sb-defimg">Default image</label>
            <select id="role-sb-defimg" v-model="form.sandbox.defaultImage" @change="touch">
              <option value="">choose</option>
              <option v-for="n in form.sandbox.images" :key="n" :value="n">{{ n }}</option>
            </select></div>
        </div>
        <p v-if="unpinned()" class="banner banner-error">An image of this role has no digest: its tag can be moved to other content.</p>
        <p class="muted small">Scope. None ticked: the server default, no choice. One ticked: used automatically. Both: each user
          picks in their settings. <b>Per user</b> shares one container (installed packages, caches, CPU and memory) across all
          the chats of a user: use per chat for untrusted or heavy chats. Changing the scope of a role in use drops the
          containers and keeps only the workspace (you are asked to confirm).</p>
        <label class="tp-check"><input type="checkbox" v-model="form.sandbox.downloadBackups" @change="touch"> Users may download
          their own workspace backups (zip)</label>
        <p class="muted small">Container limits. An empty field uses the server default. A change recreates the container at its next start.</p>
        <div class="form-row">
          <div class="field-sm"><label for="role-sb-mem">Memory</label>
            <input id="role-sb-mem" type="text" v-model="form.sandbox.memory" placeholder="e.g. 512m, 2g" @input="touch" /></div>
          <div class="field-sm"><label for="role-sb-cpus">CPUs</label>
            <input id="role-sb-cpus" type="text" v-model="form.sandbox.cpus" placeholder="e.g. 0.5, 2" @input="touch" /></div>
          <div class="field-sm"><label for="role-sb-pids">Processes (pids)</label>
            <input id="role-sb-pids" type="number" min="8" max="65536" v-model="form.sandbox.pidsLimit" placeholder="e.g. 256" @input="touch" /></div>
        </div>
        <p class="muted small">Clean-up of an idle container. After the idle time the container is stopped, or backed up
          (workspace zip plus a committed image, so installed packages survive) and removed; both are restored at the next use.
          A container with a command running is never touched. <b>Secrets written into a container end up in its image.</b>
          0 = never / forever / no limit.</p>
        <div class="form-row">
          <div class="field-sm"><label for="role-sb-idle">Idle minutes</label>
            <input id="role-sb-idle" type="number" min="0" v-model="form.sandbox.idleMinutes" placeholder="0 = never" @input="touch" /></div>
          <div class="field-sm"><label for="role-sb-action">Then</label>
            <select id="role-sb-action" v-model="form.sandbox.action" @change="touch">
              <option value="">server default (stop)</option>
              <option value="stop">stop</option>
              <option value="backup-remove">back up and remove</option>
              <option value="remove">remove (nothing kept)</option>
            </select></div>
          <div class="field-sm"><label for="role-sb-ret">Backup retention (days)</label>
            <input id="role-sb-ret" type="number" min="0" v-model="form.sandbox.retentionDays" placeholder="0 = forever" @input="touch" /></div>
          <div class="field-sm"><label for="role-sb-ws">Max workspace (MB)</label>
            <input id="role-sb-ws" type="number" min="0" v-model="form.sandbox.maxWorkspaceMb" placeholder="default 1024" @input="touch" /></div>
          <div class="field-sm"><label for="role-sb-img">Max backup image (MB)</label>
            <input id="role-sb-img" type="number" min="0" v-model="form.sandbox.maxImageMb" placeholder="default 2048" @input="touch" /></div>
          <div class="field-sm"><label for="role-sb-keep">Older backup images kept</label>
            <input id="role-sb-keep" type="number" min="0" max="100" v-model="form.sandbox.keepImages" placeholder="default 0" @input="touch" /></div>
        </div>
        <p class="muted small">A workspace over its maximum is refused at backup and reported by the sweep. A backup image over its
          maximum is not kept: only the workspace zip is. Each backup commits a new image; the older ones are removed unless kept here.</p>
      </template>
      <p v-if="form.sandbox.kind === 'shared-local'" class="banner banner-error">Shared local runs commands on the server
        machine. Outside Linux (or without bubblewrap) nothing confines them: use it for testing only.</p>
    </fieldset>
    <fieldset class="role-modes">
      <legend>Permission modes and unattended runs</legend>
      <p class="muted">The permission modes this role's users may select (all four = no limit). <b>Unattended</b>: nobody
        answers permission questions in this role's chats; anything that would ask is denied. It needs the approval
        <b>whitelist</b>: the granted tools run without a question, everything else is unavailable. Hooks, deny rules,
        <b>deny</b> and <b>ask</b> permissions, and untrusted tool output still win over the whitelist. Only
        administrators can set it, and flows of this role may then be marked unattended.</p>
      <div class="form-row">
        <label v-for="m in MODES" :key="m" class="tp-check"><input type="checkbox" :value="m" v-model="form.modes"
          @change="touch" /> {{ m }}</label>
      </div>
      <p v-if="!form.modes.length" class="banner banner-error">Select at least one mode.</p>
      <label class="tp-check"><input type="checkbox" v-model="form.unattended" :disabled="form.approval !== 'whitelist'"
        @change="touch" /> Unattended (permission requests are denied automatically; needs approval whitelist)</label>
      <p v-if="form.approval === 'whitelist' && form.unattended && asksQuestions()" class="banner banner-error">An
        unattended role cannot grant a tool that asks the user a question.</p>
    </fieldset>
    <fieldset class="role-scoped">
      <legend>Scoped instructions</legend>
      <p class="muted">Off by default. When on, chats of this role also read the instruction files of their chat
        directory, so whoever can write files there can steer the model.</p>
      <label class="tp-check"><input type="checkbox" v-model="form.scopedInstructions" @change="touch" /> Read instruction
        files of the chat directory</label>
    </fieldset>
    <fieldset class="role-provider-keys">
      <legend>Own LLM provider keys</legend>
      <p class="muted">On by default. When off, this role's users cannot enter their own API key for a provider that
        uses per-user keys (the administrator always can). OAuth logins are not affected.</p>
      <label class="tp-check"><input type="checkbox" v-model="form.ownProviderKeys" @change="touch" /> Users may enter
        their own provider key</label>
    </fieldset>
    <fieldset class="role-run-commands">
      <legend>Shell commands in flows</legend>
      <p class="muted">Off by default: only administrators may save or run a flow with a run-command step, checklist
        checks or a commit command (these run on the server). Turn on only for roles you trust with a shell.</p>
      <label class="tp-check"><input type="checkbox" v-model="form.runCommands" @change="touch" /> Users may run shell
        commands from flows</label>
    </fieldset>
    <fieldset class="role-cost-budget">
      <legend>Cost budget</legend>
      <p class="muted">Applies to each member of this role separately: every user has their own allowance per period (UTC),
        never a shared pool. The cost is an estimate from the provider prices; unpriced providers count as 0. A turn that
        starts under the limit can end over it. Calls made with the user's own provider key are not charged. Leave the
        limit empty for no budget.</p>
      <div class="form-row">
        <div class="field-sm">
          <label for="role-budget-limit">Limit (USD)</label>
          <input id="role-budget-limit" type="number" min="0.000001" step="any" v-model="form.budget.limit" placeholder="no budget" @input="touch" />
        </div>
        <div class="field-sm">
          <label for="role-budget-period">Per</label>
          <select id="role-budget-period" v-model="form.budget.period" @change="touch">
            <option value="day">day</option><option value="week">week</option>
            <option value="month">month</option><option value="total">total (no reset)</option>
          </select>
        </div>
        <div class="field-sm">
          <label for="role-budget-warn">Warn at (%)</label>
          <input id="role-budget-warn" type="number" min="1" max="100" step="1" v-model="form.budget.warn" @input="touch" />
        </div>
        <div class="field-sm">
          <label for="role-budget-action">When used up</label>
          <select id="role-budget-action" v-model="form.budget.action" @change="touch">
            <option value="block">block the runs</option><option value="warn">only warn</option>
          </select>
        </div>
        <div class="field-sm">
          <label for="role-budget-unpriced">Cost charged per turn of a model without pricing (USD)</label>
          <input id="role-budget-unpriced" type="number" min="0" step="any" v-model="form.budget.unpriced" placeholder="0" @input="touch" />
        </div>
        <div class="field-sm">
          <label for="role-budget-block-unpriced">
            <input id="role-budget-block-unpriced" type="checkbox" v-model="form.budget.blockUnpriced" @change="touch" />
            Refuse turns once a model without pricing was used in the period</label>
        </div>
        <button type="button" class="btn-sm" :disabled="form.budget.limit === ''" @click="form.budget.limit = ''; touch()">No budget</button>
      </div>
    </fieldset>
    <fieldset class="role-rate-limits">
      <legend>Limits</legend>
      <p class="muted">Counted for each member of this role separately (never a shared pool), per server node. Empty or 0
        means no limit. A change applies at the next request of each user.</p>
      <div class="form-row">
        <div class="field-sm" v-for="[key, label] in RATE_LIMITS" :key="key">
          <label :for="'role-limit-' + key">{{ label }}</label>
          <input :id="'role-limit-' + key" type="number" min="0" step="1" v-model="form.limits[key]" placeholder="no limit" @input="touch" />
        </div>
      </div>
    </fieldset>
    <fieldset class="role-model-limits">
      <legend>Model limits</legend>
      <p class="muted">Enforced by the LiteLLM proxy on the key of each member of this role (every user has their own
        allowance). Leave everything empty to use the server defaults. The budget period needs a budget.</p>
      <div class="form-row">
        <div class="field-sm">
          <label for="role-llm-budget">Budget (USD)</label>
          <input id="role-llm-budget" type="number" min="0" step="any" v-model="form.llm.maxBudget" placeholder="none" @input="touch" />
        </div>
        <div class="field-sm">
          <label for="role-llm-duration">Resets every</label>
          <input id="role-llm-duration" type="text" v-model="form.llm.budgetDuration" placeholder="30d" @input="touch" />
        </div>
        <div class="field-sm">
          <label for="role-llm-rpm">Requests / minute</label>
          <input id="role-llm-rpm" type="number" min="1" step="1" v-model="form.llm.rpm" placeholder="none" @input="touch" />
        </div>
        <div class="field-sm">
          <label for="role-llm-tpm">Tokens / minute</label>
          <input id="role-llm-tpm" type="number" min="1" step="1" v-model="form.llm.tpm" placeholder="none" @input="touch" />
        </div>
      </div>
      <div class="form-row">
        <div class="field">
          <label for="role-llm-models">Models (comma separated; empty = all)</label>
          <input id="role-llm-models" type="text" v-model="form.llm.models" @input="touch" />
        </div>
        <div class="field-sm">
          <label for="role-llm-team">Team</label>
          <input id="role-llm-team" type="text" v-model="form.llm.teamId" placeholder="none" @input="touch" />
        </div>
      </div>
    </fieldset>
    <details class="role-raw-settings">
      <summary>Raw settings (JSON)</summary>
      <p class="muted">All the settings of the role as stored. When edited here, this text is saved as it is and the fields
        above (sign-in mapping, model limits, budget) are not applied. The server checks every feature.</p>
      <textarea rows="10" v-model="form.rawSettings" aria-label="Role settings JSON" spellcheck="false"
                @input="form.rawEdited = true; touch()"></textarea>
    </details>
    <fieldset class="role-idp">
      <legend>Sign-in mapping</legend>
      <p class="muted">Identity provider groups that give this role at sign-in, one per line (<code>*</code> = any
        text, case-sensitive). When several roles match, the lowest priority wins, ties by role name.</p>
      <p v-if="!mappingEnabled" class="banner banner-info">Role mapping is disabled (Role mapping tab): these groups are
        kept but inactive.</p>
      <p v-if="role.fixed" class="banner banner-info">The admin role is only given by a group when the role mapping
        allows admin.</p>
      <div class="form-row">
        <div class="field">
          <label for="role-idp-groups">Groups</label>
          <textarea id="role-idp-groups" rows="3" v-model="form.idpGroups" placeholder="engineering&#10;team-*"
                    @input="touch"></textarea>
        </div>
        <div class="field-sm">
          <label for="role-idp-priority">Priority</label>
          <input id="role-idp-priority" type="number" step="1" v-model.number="form.idpPriority" @input="touch" />
        </div>
      </div>
    </fieldset>
    <fieldset class="tool-permissions">
      <legend>Tool permissions</legend>
      <p class="muted">Per tool name pattern (<code>*</code> = any text). <b>allow</b>: runs with no question, also in
        unattended flows. <b>ask</b>: always asked. <b>deny</b>: never runs. Deny wins over ask over allow.</p>
      <div v-for="(p, i) in form.perms" :key="i" class="form-row">
        <input type="text" v-model.trim="p.pattern" placeholder="tool or pattern, e.g. mcp__docs__*"
               :aria-label="'Tool pattern ' + (i + 1)" @input="touch" />
        <select v-model="p.decision" :aria-label="'Permission of ' + p.pattern" @change="touch">
          <option value="allow">allow (unattended)</option>
          <option value="ask">ask</option>
          <option value="deny">deny</option>
        </select>
        <button type="button" class="btn-icon" :aria-label="'Remove ' + p.pattern" @click="removePerm(i)">✕</button>
      </div>
      <button type="button" class="btn-sm" @click="addPerm">+ Add</button>
    </fieldset>
    <ToolPicker :catalog="catalog" :model-value="form.tools" mode="grant" :readonly="role.fixed" :permissions="form.perms"
                @update:model-value="onTools" />
    <div class="row-actions sticky-actions">
      <button class="btn-primary" :disabled="!form.dirty || !form.modes.length" @click="save">Save role</button>
      <button v-if="!role.fixed" class="btn-danger" :disabled="role.users > 0" :title="role.users > 0 ? 'Users still hold this role' : ''"
              @click="emit('delete')">Delete role</button>
    </div>
  </div>
`,
};

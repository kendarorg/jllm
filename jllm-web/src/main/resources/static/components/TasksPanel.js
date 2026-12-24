import {computed, onMounted, reactive, ref} from '../vendor/vue.esm-browser.prod.js';
import {toast} from '../store.js';
import {wf} from '../workflows.js';
import {setOpt} from '../flowModel.js';
import AnswerEditor from './AnswerEditor.js';
import FlowToolsForm from './FlowToolsForm.js';

const copy = o => JSON.parse(JSON.stringify(o));
const NAME = /^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/;
const VAR = /^[A-Za-z_][A-Za-z0-9_]{0,63}$/;

function blank() {
  return {name: '', version: 1, description: '', agent: '', system: '', prompt: '', vars: {}, answer: 'text'};
}

/** Slots {{name}} used in a text, in order of first use. */
function slotsIn(text) {
  const out = [];
  for (const m of String(text || '').matchAll(/\{\{\s*([^}]*?)\s*\}\}/g)) if (!out.includes(m[1])) out.push(m[1]);
  return out;
}

/**
 * The reusable task catalogue: tasks kept outside any flow, with a version and `{{variable}}` slots, runnable on their
 * own. Personal tasks belong to their owner; global tasks are managed by administrators and shared by role. A saved
 * task that changed must carry a higher version; running a task is a normal run (open it in the Runs screen).
 * Variables are plain text, substituted once: a value is never read as a template.
 */
export default {
  components: {AnswerEditor, FlowToolsForm},
  props: {me: {type: Object, required: true}},
  emits: ['started'],
  setup(props, {emit}) {
    const tasks = ref([]);
    const filter = ref('all');
    const canManageGlobal = ref(false);
    const cur = ref(null);                  // {scope, name, isNew, doc, saved, storedVersion}
    const problems = ref([]);
    const busy = ref(false);
    const running = reactive({open: false, values: {}, required: [], version: 1});
    const roleText = ref('');

    const guard = fn => async (...a) => {
      busy.value = true;
      try { return await fn(...a); } catch (e) { toast(e.message, 'error'); } finally { busy.value = false; }
    };
    const key = t => t.scope + '/' + t.name;
    const shown = computed(() => tasks.value.filter(t => filter.value === 'all' || t.scope === filter.value));
    const dirty = computed(() => !!cur.value && JSON.stringify(cur.value.doc) !== cur.value.saved);
    const readOnly = computed(() => {
      if (!cur.value) return true;
      const e = cur.value.isNew ? null : tasks.value.find(t => t.scope === cur.value.scope && t.name === cur.value.name);
      return e ? !e.canEdit : cur.value.scope === 'global' && !canManageGlobal.value;
    });
    const isGlobal = computed(() => !!cur.value && cur.value.scope === 'global');
    const varNames = computed(() => cur.value ? Object.keys(cur.value.doc.vars || {}) : []);
    const used = computed(() => cur.value ? [...new Set([...slotsIn(cur.value.doc.prompt), ...slotsIn(cur.value.doc.system)])] : []);
    const undeclared = computed(() => used.value.filter(n => !varNames.value.includes(n)));
    const localProblems = computed(() => {
      if (!cur.value) return [];
      const d = cur.value.doc, out = [];
      if (!NAME.test(d.name || '')) out.push('The name uses 1-64 letters, digits, . - _ and starts with a letter or digit.');
      if (!(Number.isInteger(d.version) && d.version >= 1)) out.push('The version is a whole number, 1 or more.');
      if (!d.prompt) out.push('The task needs a prompt.');
      if (!d.agent && !d.instead) out.push('The task needs an agent.');
      for (const n of varNames.value) if (!VAR.test(n)) out.push('Variable name ' + n + ': letters, digits and _ only.');
      for (const n of undeclared.value) out.push('The text uses {{' + n + '}}, which is not declared as a variable.');
      return out;
    });

    const load = guard(async () => {
      tasks.value = await wf.tasks();
      try { canManageGlobal.value = !!(await wf.catalog()).canManageGlobal; } catch (e) { /* none */ }
    });
    onMounted(load);

    function setDoc(scope, isNew, doc) {
      doc.scope = scope;
      if (!doc.vars) doc.vars = {};
      cur.value = {scope, name: doc.name, isNew, doc, saved: JSON.stringify(doc), storedVersion: isNew ? 0 : doc.version};
      roleText.value = (doc.roles || []).join(', ');
      problems.value = [];
      running.open = false;
    }
    const confirmLeave = () => !dirty.value || confirm('Discard the changes of this task?');
    const open = guard(async t => {
      if (!confirmLeave()) return;
      setDoc(t.scope, false, copy(await wf.task(t.scope, t.name)));
    });
    function beginNew(scope) {
      if (!confirmLeave()) return;
      setDoc(scope, true, blank());
    }
    // a changed saved task is stored as a new version: the number goes up by itself when it was not raised
    function prepared() {
      const c = cur.value, d = copy(c.doc);
      if (!c.isNew && d.version <= c.storedVersion && JSON.stringify(c.doc) !== c.saved) d.version = c.storedVersion + 1;
      if (isGlobal.value) {
        const r = roleText.value.split(',').map(x => x.trim()).filter(Boolean);
        if (r.length) d.roles = r; else delete d.roles;
      }
      return d;
    }
    const validate = guard(async () => {
      const r = await wf.validateTask(cur.value.scope, prepared());
      problems.value = r.errors;
      toast(r.errors.length ? r.errors.length + ' problem(s) found' : 'The server finds no problem', r.errors.length ? 'error' : 'success');
    });
    const save = guard(async () => {
      if (readOnly.value) return;
      if (localProblems.value.length) { problems.value = localProblems.value; toast('Not saved: fix the problems first', 'error'); return; }
      const d = prepared();
      const r = await wf.validateTask(cur.value.scope, d);
      problems.value = r.errors;
      if (r.errors.length) { toast('Not saved: ' + r.errors.length + ' problem(s)', 'error'); return; }
      if (isGlobal.value && !confirm('Save the global task "' + d.name + '" (version ' + d.version + ')? It changes for everybody it is shared with.')) return;
      await wf.saveTask(cur.value.scope, d);
      tasks.value = await wf.tasks();
      setDoc(cur.value.scope, false, copy(await wf.task(cur.value.scope, d.name)));
      toast('Saved version ' + d.version, 'success');
    });
    const remove = guard(async () => {
      const c = cur.value;
      if (!confirm('Delete the ' + c.scope + ' task "' + c.name + '"? Runs already made are not affected.')) return;
      await wf.removeTask(c.scope, c.name);
      cur.value = null;
      tasks.value = await wf.tasks();
    });

    // variables
    function addVar() {
      const n = (prompt('Name of the variable', 'topic') || '').trim();
      if (!n) return;
      if (!VAR.test(n)) { toast('A variable name uses letters, digits and _', 'error'); return; }
      if (!cur.value.doc.vars[n]) cur.value.doc.vars[n] = {};
    }
    const dropVar = n => { delete cur.value.doc.vars[n]; };
    const hasDefault = n => Object.prototype.hasOwnProperty.call(cur.value.doc.vars[n], 'default');
    const setDefault = (n, on) => { if (on) cur.value.doc.vars[n].default = ''; else delete cur.value.doc.vars[n].default; };
    const appendSlot = n => { if (n) cur.value.doc.prompt = (cur.value.doc.prompt || '') + '{{' + n + '}}'; };

    // running
    const beginRun = guard(async () => {
      if (dirty.value && !confirm('Run uses the saved version, not your unsaved changes. Continue?')) return;
      const d = copy(await wf.task(cur.value.scope, cur.value.name));
      running.values = Object.fromEntries(Object.entries(d.vars || {}).map(([k, v]) => [k, v.default !== undefined ? v.default : '']));
      running.required = Object.entries(d.vars || {}).filter(([, v]) => v.default === undefined).map(e => e[0]);
      running.version = d.version;
      running.open = true;
    });
    const doRun = guard(async () => {
      const missing = running.required.filter(k => running.values[k] === '');
      if (missing.length) { toast('Give a value for: ' + missing.join(', '), 'error'); return; }
      const run = await wf.runTask(cur.value.name, cur.value.scope, {...running.values}, running.version);
      running.open = false;
      emit('started', {...run, flow: 'task ' + cur.value.name});
    });
    return {tasks, shown, filter, cur, problems, busy, running, roleText, dirty, readOnly, isGlobal, varNames, localProblems,
      canManageGlobal, key, open, beginNew, validate, save, remove, addVar, dropVar, hasDefault, setDefault, appendSlot, beginRun,
      doRun, setOpt};
  },
  template: `
  <section class="fl" aria-label="Tasks">
    <aside class="fl-list">
      <div class="fl-filter" role="group" aria-label="Show">
        <button v-for="f in ['all', 'personal', 'global']" :key="f" type="button" class="btn-sm" :class="{active: filter === f}"
                :aria-pressed="filter === f" @click="filter = f">{{ f === 'all' ? 'All' : f === 'personal' ? 'Personal' : 'Global' }}</button>
      </div>
      <ul class="fl-items">
        <li v-for="t in shown" :key="key(t)">
          <button type="button" class="fl-item" :class="{active: cur && !cur.isNew && cur.scope === t.scope && cur.name === t.name}" @click="open(t)">
            <span class="fl-name">{{ t.name }}</span>
            <span class="badge" :class="t.scope === 'global' ? 'global' : 'own'">{{ t.scope === 'global' ? 'Global' : 'Personal' }}</span>
            <small class="muted">v{{ t.version }}<template v-if="t.scope === 'global'"> · {{ t.roles.length ? 'for ' + t.roles.join(', ') : 'everybody' }}</template></small>
            <small v-if="t.description" class="muted">{{ t.description }}</small>
          </button>
        </li>
        <li v-if="!shown.length" class="empty">No tasks here.</li>
      </ul>
      <div class="row-actions">
        <button class="btn-primary" type="button" @click="beginNew('personal')">New task</button>
        <button v-if="canManageGlobal" class="btn-sm" type="button" @click="beginNew('global')">New global task</button>
      </div>
    </aside>

    <div class="fl-main">
      <p v-if="!cur" class="empty">Select a task or create a new one. A task is a prompt with variables and a typed answer that runs on its own, without a flow.</p>
      <template v-else>
        <div class="fl-head">
          <h3><span class="fl-title">{{ cur.name || 'New task' }}</span>
            <span class="badge" :class="isGlobal ? 'global' : 'own'">{{ isGlobal ? 'Global' : 'Personal' }}</span>
            <span class="badge">version {{ cur.doc.version }}</span>
            <span v-if="dirty" class="fl-dirty" title="Unsaved changes" aria-label="Unsaved changes">●</span>
            <span v-if="readOnly" class="badge">read only</span></h3>
          <div class="row-actions">
            <button v-if="!cur.isNew" type="button" class="btn-sm" :disabled="busy" @click="beginRun">Run</button>
            <button v-if="!readOnly" type="button" class="btn-sm" :disabled="busy" @click="validate">Validate</button>
            <button v-if="!readOnly" type="button" class="btn-primary" :disabled="busy || !dirty && !cur.isNew" @click="save">Save</button>
            <button v-if="!readOnly && !cur.isNew" type="button" class="btn-danger" :disabled="busy" @click="remove">Delete</button>
          </div>
        </div>

        <form v-if="running.open" class="card fl-start" @submit.prevent="doRun">
          <div class="row-actions">
            <h4>Run {{ cur.name }} (version {{ running.version }})</h4>
            <button class="btn-primary" type="submit" :disabled="busy">Run</button>
            <button class="btn-sm" type="button" @click="running.open = false">Cancel</button>
          </div>
          <template v-for="(v, k) in running.values" :key="k">
            <label :for="'tk-run-' + k">{{ k }}<small v-if="running.required.includes(k)" class="muted"> (required)</small></label>
            <input :id="'tk-run-' + k" type="text" v-model="running.values[k]" />
          </template>
          <p v-if="!Object.keys(running.values).length">This task takes no variables.</p>
        </form>

        <ul v-if="problems.length || localProblems.length" class="sf-problems">
          <li v-for="p in (problems.length ? problems : localProblems)" :key="p" class="err">{{ p }}</li></ul>

        <div class="tf-main">
          <div class="sf-row">
            <div class="field"><label for="tk-name">Name</label>
              <input id="tk-name" type="text" v-model="cur.doc.name" :readonly="readOnly || !cur.isNew" /></div>
            <div class="field"><label for="tk-version">Version</label>
              <input id="tk-version" type="number" min="1" step="1" v-model.number="cur.doc.version" :readonly="readOnly" />
              <small class="muted">A changed task is saved with a higher version.</small></div>
            <div class="field"><label for="tk-agent">Agent</label>
              <input id="tk-agent" type="text" :value="cur.doc.agent || ''" :readonly="readOnly" @change="setOpt(cur.doc, 'agent', $event.target.value.trim())" /></div>
            <div v-if="isGlobal" class="field"><label for="tk-roles">Shared with roles</label>
              <input id="tk-roles" type="text" v-model="roleText" :readonly="readOnly" placeholder="empty = everybody" /></div>
          </div>
          <div class="field"><label for="tk-desc">Description</label>
            <input id="tk-desc" type="text" :value="cur.doc.description || ''" :readonly="readOnly" @change="setOpt(cur.doc, 'description', $event.target.value)" /></div>
          <div class="field"><label for="tk-system">System prompt</label>
            <input id="tk-system" type="text" :value="cur.doc.system || ''" :readonly="readOnly" @change="setOpt(cur.doc, 'system', $event.target.value)" /></div>
          <div class="field"><label for="tk-prompt">Prompt</label>
            <textarea id="tk-prompt" rows="6" v-model="cur.doc.prompt" :readonly="readOnly"></textarea>
            <select v-if="!readOnly && varNames.length" class="sf-slot" aria-label="Insert variable" @change="appendSlot($event.target.value); $event.target.value = ''">
              <option value="">insert variable…</option><option v-for="n in varNames" :key="n" :value="n" v-text="'{{' + n + '}}'"></option></select>
            <small class="muted">Variables are plain text slots written <code v-pre>{{name}}</code>. A value is put in once; it is never read as a template.</small></div>

          <div class="field"><label>Variables</label>
            <table v-if="varNames.length" class="kv-table">
              <thead><tr><th>Name</th><th>Default</th><th>Description</th><th></th></tr></thead>
              <tbody>
                <tr v-for="n in varNames" :key="n">
                  <td><code>{{ n }}</code></td>
                  <td><label class="tp-check"><input type="checkbox" :checked="hasDefault(n)" :disabled="readOnly" @change="setDefault(n, $event.target.checked)" /> has default</label>
                    <input v-if="hasDefault(n)" type="text" :aria-label="'Default of ' + n" v-model="cur.doc.vars[n].default" :readonly="readOnly" /></td>
                  <td><input type="text" :aria-label="'Description of ' + n" :value="cur.doc.vars[n].description || ''" :readonly="readOnly"
                             @change="setOpt(cur.doc.vars[n], 'description', $event.target.value)" /></td>
                  <td><button v-if="!readOnly" type="button" class="btn-sm" :aria-label="'Remove ' + n" @click="dropVar(n)">Remove</button></td>
                </tr></tbody></table>
            <button v-if="!readOnly" type="button" class="btn-sm" @click="addVar">+ Variable</button></div>

          <AnswerEditor :task="cur.doc" :read-only="readOnly" id-prefix="tk" />
          <FlowToolsForm :key="cur.scope + '/' + cur.name + (cur.isNew ? ':new' : '')" :doc="cur.doc" kind="task"
                         :scope="cur.scope" :name="cur.name" :is-new="cur.isNew" :is-admin="canManageGlobal" :read-only="readOnly" />
        </div>
      </template>
    </div>
  </section>
`,
};

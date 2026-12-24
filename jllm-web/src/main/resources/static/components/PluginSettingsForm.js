import {computed, nextTick, reactive, ref, watch} from '../vendor/vue.esm-browser.prod.js';
import {fromDraft, origin, range, same, show, toDraft} from '../pluginFields.js';
import KeyValueTable from './KeyValueTable.js';

/**
 * The settings of a plugin at one level, drawn from the fields the server describes. A field without a value of this
 * level shows the inherited one. `save` gets what changed, {settings: {key: value, or null for a reset}, locked: {key:
 * bool}}, and returns once `fields` holds the server's answer; when it fails the input stays and the message is shown.
 */
export default {
  components: {KeyValueTable},
  props: {
    fields: {type: Array, required: true},
    level: {type: String, required: true},       // GLOBAL | ROLE | USER
    save: {type: Function, required: true},
    formId: {type: String, required: true},      // prefix of the ids of the inputs, unique in the page
    label: {type: String, required: true},       // what the form is about, for screen readers
  },
  setup(props) {
    const drafts = reactive({});     // key -> {draft, own: a value of this level, reset: goes back to the inherited one}
    const locks = reactive({});      // key -> bool, only for the fields that can be locked
    const errors = reactive({});     // key -> message
    const error = ref('');
    const saved = ref(false);
    const busy = ref(false);
    let sent = {};                   // what the running save sent: an answer replaces only that

    const canLock = f => props.level === 'GLOBAL' && f.locked !== undefined;
    const readOnly = f => props.level === 'USER' && f.locked === true;
    // a field only roles or users set: the administrator can lock it, not give it a global value
    const lockOnly = f => props.level === 'GLOBAL' && !f.levels.includes('GLOBAL');
    const fresh = f => ({draft: toDraft(f, f.value !== undefined ? f.value : f.effective), own: f.value !== undefined, reset: false});
    const dirty = f => !!drafts[f.key] && !same(drafts[f.key], fresh(f));
    const lockDirty = f => canLock(f) && locks[f.key] !== f.locked;

    // synchronous: the edits must be compared with the fields they were made on
    watch(() => props.fields, (now, before) => {
      const edited = new Set((before || []).filter(f => dirty(f) && !same(drafts[f.key], sent[f.key])).map(f => f.key));
      const locksEdited = new Set((before || []).filter(f => lockDirty(f) && sent['lock ' + f.key] === undefined).map(f => f.key));
      for (const f of now) {
        if (!edited.has(f.key) || readOnly(f)) drafts[f.key] = fresh(f);
        if (canLock(f) && !locksEdited.has(f.key)) locks[f.key] = f.locked;
      }
    }, {immediate: true, flush: 'sync'});

    const edit = (f, draft) => {
      const clean = fresh(f);
      // an inherited value typed back is inherited again
      drafts[f.key] = {draft, own: clean.own || !same(draft, clean.draft), reset: false};
      delete errors[f.key];
      saved.value = false;
    };
    const pin = f => { drafts[f.key].own = true; saved.value = false; };
    const reset = f => {
      drafts[f.key] = f.value !== undefined ? {...fresh(f), own: false, reset: true} : fresh(f);
      delete errors[f.key];
      saved.value = false;
    };
    const undo = f => { drafts[f.key] = fresh(f); delete errors[f.key]; };
    const setLock = (f, locked) => { locks[f.key] = locked; saved.value = false; };
    const discard = () => {
      for (const f of props.fields) { undo(f); if (canLock(f)) locks[f.key] = f.locked; }
      error.value = '';
    };
    const changed = computed(() => props.fields.some(f => dirty(f) || lockDirty(f)));

    async function submit() {
      if (busy.value || !changed.value) return;
      error.value = ''; saved.value = false;
      const settings = {}, locked = {};
      sent = {};
      for (const f of props.fields) {
        delete errors[f.key];
        if (lockDirty(f)) { locked[f.key] = locks[f.key]; sent['lock ' + f.key] = true; }
        if (!dirty(f)) continue;
        try {
          const value = drafts[f.key].reset ? null : fromDraft(f, drafts[f.key].draft);
          if (value === null && f.value === undefined) { undo(f); continue; }   // emptied, and nothing was set here
          settings[f.key] = value;
          sent[f.key] = {...drafts[f.key]};
        } catch (e) { errors[f.key] = e.message; }
      }
      if (props.fields.some(f => errors[f.key])) { sent = {}; focusError(); return; }
      const body = {};
      if (Object.keys(settings).length) body.settings = settings;
      if (Object.keys(locked).length) body.locked = locked;
      if (!Object.keys(body).length) { sent = {}; return; }
      busy.value = true;
      try {
        await props.save(body);
        saved.value = true;
      } catch (e) {
        error.value = e.message;
      } finally {
        await nextTick();   // the fields of the answer are in
        busy.value = false;
        sent = {};
      }
    }
    const id = f => props.formId + '-' + f.key;
    const focusError = () => {
      const f = props.fields.find(x => errors[x.key]);
      const el = f && document.getElementById(id(f));
      if (el) el.focus();
    };
    // the ids of the texts that explain an input
    const described = f => [id(f) + '-help', id(f) + '-from', errors[f.key] ? id(f) + '-error' : ''].filter(x => x).join(' ');
    const from = f => {
      const d = drafts[f.key];
      if (d.reset) return 'Goes back to the inherited value when saved';
      return d.own && f.value === undefined ? 'Will be set here when saved' : origin(f, props.level);
    };
    // one button, so that the focus stays on it when its meaning changes
    const UNDO = {name: 'Undo', title: 'Keep the value', run: undo};
    const RESET = {name: 'Reset', title: 'Go back to the inherited value', run: reset};
    const PIN = {name: 'Pin', title: 'Set this value here, even when the inherited one changes', run: pin};
    const action = f => drafts[f.key].reset ? UNDO : drafts[f.key].own ? RESET
      : f.effective !== undefined && f.effective !== null ? PIN : null;
    const sentence = text => /[.!?]$/.test(text) ? text : text + '.';
    const hasDefault = f => f.default !== undefined && f.default !== null && (f.value !== undefined || f.origin !== 'default');
    return {drafts, locks, errors, error, saved, busy, canLock, readOnly, lockOnly, edit, action, sentence, setLock, discard, changed, submit,
      id, described, from, hasDefault, range, show, origin};
  },
  template: `
  <form class="plugin-form" :aria-label="label" novalidate @submit.prevent="submit">
    <div v-for="f in fields" :key="f.key" class="plugin-field" role="group" :aria-labelledby="id(f) + '-label'">
      <template v-if="readOnly(f)">
        <div class="plugin-field-head"><span :id="id(f) + '-label'" class="plugin-field-name">{{ f.label }}</span></div>
        <output class="plugin-value">{{ show(f, f.effective) }}</output>
        <p :id="id(f) + '-from'" class="muted small">Set by the administrator</p>
        <p v-if="f.help" class="muted small">{{ f.help }}</p>
      </template>
      <template v-else-if="lockOnly(f)">
        <div class="plugin-field-head"><span :id="id(f) + '-label'" class="plugin-field-name">{{ f.label }}</span></div>
        <p class="muted small"><template v-if="f.help">{{ sentence(f.help) }} </template>It has no global value.</p>
        <label v-if="canLock(f)" class="tp-check"><input type="checkbox" role="switch" :checked="!locks[f.key]"
          @change="setLock(f, !$event.target.checked)" /> Users can change this</label>
      </template>
      <template v-else>
        <div class="plugin-field-head">
          <label v-if="f.type !== 'STRING_MAP'" :id="id(f) + '-label'" :for="id(f)" class="plugin-field-name">{{ f.label }}</label>
          <span v-else :id="id(f) + '-label'" class="plugin-field-name">{{ f.label }}</span>
          <span v-if="f.restart" class="badge warn">needs a restart</span>
        </div>
        <input v-if="f.type === 'BOOL'" :id="id(f)" type="checkbox" :checked="drafts[f.key].draft"
               :disabled="drafts[f.key].reset" :aria-describedby="described(f)" @change="edit(f, $event.target.checked)" />
        <select v-else-if="f.type === 'ENUM'" :id="id(f)" :value="drafts[f.key].draft" :disabled="drafts[f.key].reset"
                :aria-describedby="described(f)" @change="edit(f, $event.target.value)">
          <option v-if="f.effective === undefined || f.effective === null" value="">not set</option>
          <option v-for="o in f.options" :key="o" :value="o">{{ o }}</option>
        </select>
        <textarea v-else-if="f.type === 'STRING_LIST'" :id="id(f)" rows="3" spellcheck="false" :value="drafts[f.key].draft"
                  :disabled="drafts[f.key].reset" :aria-describedby="described(f)" @input="edit(f, $event.target.value)"></textarea>
        <KeyValueTable v-else-if="f.type === 'STRING_MAP'" :model-value="drafts[f.key].draft" :read-only="drafts[f.key].reset"
                       @update:model-value="edit(f, $event)" />
        <input v-else :id="id(f)" type="text" spellcheck="false" autocomplete="off" :value="drafts[f.key].draft"
               :inputmode="f.type === 'INT' || f.type === 'NUMBER' ? 'decimal' : null"
               :placeholder="f.type === 'SECRET_REF' ? 'env:NAME' : f.type === 'SIZE' ? 'e.g. 256MB' : null"
               :disabled="drafts[f.key].reset" :aria-invalid="errors[f.key] ? 'true' : null" :aria-describedby="described(f)"
               @input="edit(f, $event.target.value)" />
        <p v-if="errors[f.key]" :id="id(f) + '-error'" class="error" role="alert">{{ errors[f.key] }}</p>
        <p :id="id(f) + '-help'" class="muted small">
          <template v-if="f.help">{{ sentence(f.help) }} </template>
          <template v-if="f.type === 'STRING_LIST'">One per line. </template>
          <template v-if="f.type === 'SECRET_REF'">The name of an environment variable of the server, never the secret. </template>
          <template v-if="range(f)">Allowed: {{ range(f) }}. </template>
          <template v-if="hasDefault(f)">Default: {{ show(f, f.default) }}.</template>
        </p>
        <div class="plugin-from">
          <span :id="id(f) + '-from'" class="muted small">{{ from(f) }}</span>
          <button v-if="action(f)" type="button" class="btn-muted" :title="action(f).title" :aria-label="action(f).name + ': ' + f.label"
                  @click="action(f).run(f)">{{ action(f).name }}</button>
        </div>
        <label v-if="canLock(f)" class="tp-check"><input type="checkbox" role="switch" :checked="!locks[f.key]"
          @change="setLock(f, !$event.target.checked)" /> Users can change this</label>
      </template>
    </div>
    <p v-if="error" class="banner banner-error" role="alert">{{ error }}</p>
    <p v-if="saved" class="banner banner-ok" role="status">Saved.</p>
    <div v-if="fields.some(f => !readOnly(f))" class="row-actions">
      <button type="submit" class="btn-primary" :disabled="busy || !changed">Save</button>
      <button type="button" class="btn-sm" :disabled="busy || !changed" @click="discard">Discard</button>
    </div>
  </form>
`,
};

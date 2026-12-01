import {computed, onMounted, ref} from '../vendor/vue.esm-browser.prod.js';
import {api} from '../api.js';
import {toast} from '../store.js';
import {wf} from '../workflows.js';
import ToolPicker, {wildcard} from './ToolPicker.js';

/**
 * The tools of one flow (kind 'flow') or catalogue task (kind 'task'). Two separate controls:
 * - the limit (`allowedTools` in the definition): written by an administrator only, saved with the flow; everybody
 *   else sees it read only. The server refuses any other write.
 * - the user's own switches: the tools the user turns off for their runs of this flow, kept in their profile and saved
 *   on their own, whoever owns the flow. Only tools the role allows and the limit lets through are listed.
 * A run may use the tools of the user's role that the limit lets through, minus the switched-off ones. Tools a task lists
 * itself can only narrow this further.
 */
export default {
  components: {ToolPicker},
  props: {
    doc: {type: Object, required: true},
    kind: {type: String, default: 'flow'},
    scope: {type: String, required: true},
    name: {type: String, default: ''},
    isNew: {type: Boolean, default: false},
    isAdmin: {type: Boolean, default: false},
    readOnly: {type: Boolean, default: false},
  },
  setup(props) {
    const catalog = ref(null);          // the tools of the signed-in user's role
    const disabled = ref([]);
    const dirty = ref(false);
    const busy = ref(false);
    const loadError = ref('');

    const limited = computed(() => Array.isArray(props.doc.allowedTools));
    const allowedBy = n => !limited.value || props.doc.allowedTools.some(p => wildcard(p, n));
    const canEditLimit = computed(() => props.isAdmin && !props.readOnly);

    /** The role's catalog narrowed by the limit: what the user can still switch. */
    const visible = computed(() => {
      const c = catalog.value;
      if (!c) return null;
      const keep = s => ({...s, tools: (s.tools || []).filter(t => allowedBy(t.name))});
      return {
        ...c,
        tools: (c.tools || []).filter(t => allowedBy(t.name)),
        mcp: (c.mcp || []).map(keep).filter(s => s.tools.length),
        api: (c.api || []).map(keep).filter(s => s.tools.length),
      };
    });
    const names = computed(() => {
      const v = visible.value;
      if (!v) return [];
      return [...(v.tools || []).map(t => t.name), ...(v.mcp || []).flatMap(s => s.tools.map(t => t.name)),
        ...(v.api || []).flatMap(s => s.tools.map(t => t.name))];
    });
    const effective = computed(() => names.value.filter(n => !disabled.value.some(p => wildcard(p, n))));

    const settingsPath = () => props.kind === 'task' ? wf.taskToolSettings : wf.toolSettings;
    async function load() {
      loadError.value = '';
      try { catalog.value = await api('/api/me/tools'); } catch (e) { loadError.value = e.message; }
      if (props.isNew) return;
      try {
        disabled.value = (await settingsPath()(props.scope, props.name)).disabledTools || [];
        dirty.value = false;
      } catch (e) { loadError.value = e.message; }
    }
    onMounted(load);

    function onSwitch(v) { disabled.value = v; dirty.value = true; }
    async function save() {
      busy.value = true;
      try {
        const put = props.kind === 'task' ? wf.setTaskToolSwitches : wf.setToolSwitches;
        const r = await put(props.scope, props.name, disabled.value);
        disabled.value = r.disabledTools || [];
        dirty.value = false;
        toast('Tool switches saved; they apply to your next run', 'success');
      } catch (e) { toast(e.message, 'error'); } finally { busy.value = false; }
    }

    function setLimited(on) {
      if (on) props.doc.allowedTools = ['*'];
      else delete props.doc.allowedTools;
    }
    function onLimit(v) { props.doc.allowedTools = v; }

    return {catalog, disabled, dirty, busy, loadError, limited, canEditLimit, visible, effective, names, load, onSwitch, save,
      setLimited, onLimit};
  },
  template: `
  <div class="sf ft">
    <p v-if="loadError" class="err" role="alert">{{ loadError }}</p>

    <fieldset v-if="isAdmin || limited" class="ft-limit">
      <legend>Limit of the {{ kind }} (administrators)</legend>
      <p class="muted small">The tools this {{ kind }} may use at most, whoever runs it. It is saved with the {{ kind }} and only an
        administrator can set, change or remove it. Nothing ticked below means no tool at all.</p>
      <label class="checkbox-row"><input type="checkbox" :checked="limited" :disabled="!canEditLimit"
             @change="setLimited($event.target.checked)" /><span>Limit the tools of this {{ kind }}</span></label>
      <p v-if="!isAdmin" class="muted small">Set by an administrator: you can switch tools off below, never on.</p>
      <ToolPicker v-if="limited && catalog" :catalog="catalog" :model-value="doc.allowedTools" mode="grant"
                  :readonly="!canEditLimit" @update:model-value="onLimit" />
      <p v-if="canEditLimit && limited" class="muted small">Save the {{ kind }} to apply the limit.</p>
    </fieldset>

    <fieldset class="ft-switch">
      <legend>Your tools for this {{ kind }}</legend>
      <p class="muted small">Tools your role allows{{ limited ? ' and the limit above lets through' : '' }}. Switch off the ones you do
        not want in your runs of this {{ kind }}; it can only narrow, and it is yours alone. A tool list written in a
        task narrows it further.</p>
      <p v-if="isNew" class="muted">Save the {{ kind }} first; then you can switch tools off for it.</p>
      <template v-else-if="visible">
        <ToolPicker :catalog="visible" :model-value="disabled" mode="toggle" @update:model-value="onSwitch" />
        <div class="row-actions">
          <button type="button" class="btn-primary" :disabled="!dirty || busy" @click="save">Save my switches</button>
          <button type="button" class="btn-sm" :disabled="!dirty || busy" @click="load">Discard</button>
        </div>
        <details class="ft-effective">
          <summary>Tools your runs of this {{ kind }} can use: {{ effective.length }}</summary>
          <span v-for="n in effective" :key="n" class="chip"><code>{{ n }}</code></span>
          <span v-if="!effective.length" class="muted">none</span>
        </details>
      </template>
      <div v-else-if="!loadError" class="spinner"></div>
    </fieldset>
  </div>
`,
};

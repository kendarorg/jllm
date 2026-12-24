import {ref, watch} from '../vendor/vue.esm-browser.prod.js';
import {api, put} from '../api.js';
import {toast} from '../store.js';
import PluginSettingsForm from './PluginSettingsForm.js';

/** The plugin settings of a role or of the signed-in user: the plugins with fields of that level, a form for each. */
export default {
  components: {PluginSettingsForm},
  props: {
    base: {type: String, required: true},      // /api/me/plugins or /api/admin/roles/<role>/plugins
    level: {type: String, required: true},     // ROLE | USER
    empty: {type: String, required: true},     // what to say when no plugin has a field of this level
  },
  setup(props) {
    const plugins = ref(null);
    watch(() => props.base, async base => {
      plugins.value = null;
      try {
        const r = await api(base);
        if (props.base === base) plugins.value = r.plugins;
      } catch (e) { toast(e.message, 'error'); }
    }, {immediate: true});
    async function save(p, body) {
      const base = props.base;
      const view = await put(base + '/' + encodeURIComponent(p.id), body);
      if (props.base === base) plugins.value = plugins.value.map(x => x.id === p.id ? view : x);
    }
    return {plugins, save};
  },
  template: `
  <p v-if="!plugins" class="spinner"></p>
  <p v-else-if="!plugins.length" class="empty">{{ empty }}</p>
  <section v-for="p in plugins || []" :key="base + p.id" class="card plugin-card" :aria-labelledby="'plugin-' + level + '-' + p.id">
    <h3 :id="'plugin-' + level + '-' + p.id"><code>{{ p.id }}</code></h3>
    <p>{{ p.description }}</p>
    <PluginSettingsForm :fields="p.fields" :level="level" :form-id="'plugin-' + level + '-' + p.id + '-field'"
                        :label="'Settings of ' + p.id" :save="body => save(p, body)" />
  </section>
`,
};

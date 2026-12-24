import {api, onMounted, openItem, ref, toast, updateItem} from '../../../../host.js';

export default {
  props: {me: {type: Object, required: true}, param: {default: null}},
  setup() {
    const role = ref('');
    onMounted(async () => { role.value = (await api('/api/me')).role; });
    const silence = () => { updateItem('menuprobe/gauge', {badge: 0, notice: null}); toast('Silenced', 'success'); };
    const fail = () => { throw new Error('the needle broke'); };
    return {role, silence, fail, openItem};
  },
  template: `
  <section class="gauge" aria-label="Gauge">
    <p>{{ me.name }} ({{ role }}) reads {{ param || 'everything' }}</p>
    <button @click="openItem('menuprobe/gauge', 'pressure')">Pressure</button>
    <button @click="silence">Silence</button>
    <button @click="fail">Break</button>
  </section>
`,
};

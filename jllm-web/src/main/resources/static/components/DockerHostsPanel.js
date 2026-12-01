import {onMounted, reactive, ref} from '../vendor/vue.esm-browser.prod.js';
import {api, put} from '../api.js';
import {toast} from '../store.js';

/**
 * The docker hosts the sandbox containers may run on: an allowlist of named hosts (each with its own truststore for
 * the https sandbox daemon) and the main one. Without a main host the server's DOCKER_HOST is used. A user can be
 * pointed at one entry in the Users tab, never at a free URL. Admins only.
 */
export default {
  emits: ['changed'],
  setup(_, {emit}) {
    const state = ref(null);
    const form = reactive({main: '', hosts: [], dirty: false});
    const guard = fn => async (...a) => { try { return await fn(...a); } catch (e) { toast(e.message, 'error'); } };
    const fill = s => {
      state.value = s;
      form.main = s.main || '';
      form.hosts = (s.hosts || []).map(h => ({name: h.name, host: h.host, trustStore: h.trustStore || '',
        trustStorePassword: h.trustStorePassword || '', allowInsecure: !!h.allowInsecure}));
      form.dirty = false;
    };
    const load = guard(async () => { fill(await api('/api/admin/sandbox/docker-hosts')); });
    const touch = () => { form.dirty = true; };
    const add = () => { form.hosts.push({name: '', host: '', trustStore: '', trustStorePassword: '', allowInsecure: false}); touch(); };
    const remove = i => { form.hosts.splice(i, 1); if (!form.hosts.some(h => h.name === form.main)) form.main = ''; touch(); };
    const used = name => (state.value.inUse || []).includes(name);
    const save = guard(async () => {
      fill(await put('/api/admin/sandbox/docker-hosts', {
        main: form.main || null,
        hosts: form.hosts.map(h => ({name: h.name.trim(), host: h.host.trim(), trustStore: h.trustStore.trim() || null,
          trustStorePassword: h.trustStorePassword.trim() || null, allowInsecure: h.allowInsecure}))}));
      toast('Docker hosts saved; they apply to containers started from now on', 'success');
      emit('changed');
    });
    onMounted(load);
    return {state, form, touch, add, remove, used, save};
  },
  template: `
  <div class="docker-hosts">
    <p v-if="!state" class="spinner"></p>
    <template v-else>
      <p class="muted">Allowed docker hosts for the sandbox containers. The <b>main</b> host is used by every user without
        an override; without one the server's <code>DOCKER_HOST</code> applies. A user override (Users tab) can only name an entry
        of this list. Use the rootless docker daemon, reached over <code>tcp://</code> with TLS or <code>ssh://</code>.
        The sandbox daemons on a remote host are reached over https: give the truststore (PKCS12 or JKS) that trusts them, and its
        password as an <code>env:NAME</code> reference. <b>Allow insecure</b> means plain http to those daemons: trusted network only.
        Changing a host does not move running containers.</p>
      <p v-if="!state.editable" class="banner banner-info">Read-only: no settings store.</p>
      <fieldset :disabled="!state.editable">
        <legend>Hosts</legend>
        <div v-for="(h, i) in form.hosts" :key="i" class="form-row">
          <div class="field-sm"><label :for="'dh-name-' + i">Name</label>
            <input :id="'dh-name-' + i" type="text" v-model="h.name" placeholder="gpu-1" @input="touch" /></div>
          <div class="field-sm"><label :for="'dh-host-' + i">Endpoint</label>
            <input :id="'dh-host-' + i" type="text" v-model="h.host" placeholder="tcp://host:2376 or ssh://user@host" @input="touch" /></div>
          <div class="field-sm"><label :for="'dh-ts-' + i">Truststore</label>
            <input :id="'dh-ts-' + i" type="text" v-model="h.trustStore" placeholder="/etc/jllm/host.p12" @input="touch" /></div>
          <div class="field-sm"><label :for="'dh-pw-' + i">Truststore password</label>
            <input :id="'dh-pw-' + i" type="text" v-model="h.trustStorePassword" placeholder="env:JLLM_TS_PASSWORD" @input="touch" /></div>
          <label class="tp-check"><input type="checkbox" v-model="h.allowInsecure" @change="touch" /> Allow insecure</label>
          <button class="btn-danger" @click="remove(i)" :disabled="used(h.name)"
                  :title="used(h.name) ? 'A user has this host as their override' : ''">Remove</button>
        </div>
        <div class="form-row">
          <button @click="add">Add host</button>
          <div class="field-sm"><label for="dh-main">Main host</label>
            <select id="dh-main" v-model="form.main" @change="touch">
              <option value="">the server's DOCKER_HOST</option>
              <option v-for="h in form.hosts.filter(x => x.name.trim())" :key="h.name" :value="h.name.trim()">{{ h.name }}</option>
            </select></div>
          <button :disabled="!form.dirty" @click="save">Save</button>
        </div>
      </fieldset>
    </template>
  </div>`,
};

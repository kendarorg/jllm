import {onMounted, reactive, ref} from '../vendor/vue.esm-browser.prod.js';
import {api, del, post, put} from '../api.js';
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
    const form = reactive({main: '', placement: 'main', hosts: [], dirty: false});
    const guard = fn => async (...a) => { try { return await fn(...a); } catch (e) { toast(e.message, 'error'); } };
    const fill = s => {
      state.value = s;
      form.main = s.main || '';
      form.placement = s.placement || 'main';
      form.hosts = (s.hosts || []).map(h => ({name: h.name, host: h.host, trustStore: h.trustStore || '',
        trustStorePassword: h.trustStorePassword || '', allowInsecure: !!h.allowInsecure, lost: !!h.lost, saved: true}));
      form.dirty = false;
    };
    const load = guard(async () => { fill(await api('/api/admin/sandbox/docker-hosts')); });
    const touch = () => { form.dirty = true; };
    const add = () => { form.hosts.push({name: '', host: '', trustStore: '', trustStorePassword: '', allowInsecure: false, lost: false, saved: false}); touch(); };
    const recovered = ref(null);
    const markLost = guard(async h => {
      if (!confirm('Docker host ' + h.name + ' is gone? Nobody is placed on it any more, and each of its users and chats '
          + 'gets a new container on another host from its newest workspace snapshot: what changed since that snapshot is '
          + 'lost. Whatever is left on it is removed if it answers again.')) return;
      const s = await post('/api/admin/sandbox/docker-hosts/' + encodeURIComponent(h.name) + '/lost');
      recovered.value = {host: h.name, owners: s.recovered || []};
      fill(s);
      toast('Docker host ' + h.name + ' marked lost: ' + recovered.value.owners.length + ' owner(s) moved', 'success');
      emit('changed');
    });
    const clearLost = guard(async h => {
      fill(await del('/api/admin/sandbox/docker-hosts/' + encodeURIComponent(h.name) + '/lost'));
      toast('Docker host ' + h.name + ' can be used again', 'success');
      emit('changed');
    });
    const remove = i => {
      form.hosts.splice(i, 1);
      if (!form.hosts.some(h => h.name === form.main)) form.main = '';
      if (!form.hosts.length) form.placement = 'main';
      touch();
    };
    const used = name => (state.value.inUse || []).includes(name);
    const save = guard(async () => {
      fill(await put('/api/admin/sandbox/docker-hosts', {
        main: form.main || null,
        placement: form.placement,
        hosts: form.hosts.map(h => ({name: h.name.trim(), host: h.host.trim(), trustStore: h.trustStore.trim() || null,
          trustStorePassword: h.trustStorePassword.trim() || null, allowInsecure: h.allowInsecure,
          lost: h.lost || null}))}));
      toast('Docker hosts saved; they apply to containers started from now on', 'success');
      emit('changed');
    });
    onMounted(load);
    return {state, form, touch, add, remove, used, save, recovered, markLost, clearLost};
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
        Changing a host does not move running containers. <b>Spread over every host</b> puts each user without an override
        (or each chat, in chat scope) on the host with the fewest containers when its first container is made; it stays
        there afterwards, and the main host is not used. Leave it on <b>main host</b> when some hosts are meant only for
        the users you point at them (a GPU host, say). <b>Host lost</b> is for a host that is gone: nobody is placed on it
        any more (an override naming it is ignored), and each of its users and chats gets a new container on another host
        from its newest workspace snapshot. When it answers again the sweep removes what is left on it; <b>Use again</b>
        works only after that.</p>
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
          <span v-if="h.lost" class="badge warn" title="Nobody is placed on it; whatever is left on it is removed when it answers">lost</span>
          <button v-if="h.saved && !h.lost" class="btn-danger" @click="markLost(h)" :disabled="form.dirty"
                  :title="form.dirty ? 'Save or reload the list first' : 'The host is gone: move its users to other hosts'">Host lost</button>
          <button v-if="h.saved && h.lost" @click="clearLost(h)" :disabled="form.dirty"
                  title="Use the host again: only once it answers and holds no sandbox container nor volume">Use again</button>
          <button class="btn-danger" @click="remove(i)" :disabled="used(h.name)"
                  :title="used(h.name) ? 'A user has this host as their override' : ''">Remove</button>
        </div>
        <div class="form-row">
          <button @click="add">Add host</button>
          <div class="field-sm"><label for="dh-placement">Users without an override</label>
            <select id="dh-placement" v-model="form.placement" @change="touch">
              <option value="main">go to the main host</option>
              <option value="least-loaded" :disabled="!form.hosts.length">spread over every host (least loaded)</option>
            </select></div>
          <div class="field-sm"><label for="dh-main">Main host</label>
            <select id="dh-main" v-model="form.main" @change="touch" :disabled="form.placement === 'least-loaded'"
                    :title="form.placement === 'least-loaded' ? 'Not used: users are spread over every host' : ''">
              <option value="">the server's DOCKER_HOST</option>
              <option v-for="h in form.hosts.filter(x => x.name.trim())" :key="h.name" :value="h.name.trim()">{{ h.name }}</option>
            </select></div>
          <button :disabled="!form.dirty" @click="save">Save</button>
        </div>
      </fieldset>
      <div v-if="recovered" class="recovered">
        <h4>Moved from {{ recovered.host }}</h4>
        <p v-if="!recovered.owners.length" class="muted">No container was on it.</p>
        <table v-else class="grid">
          <thead><tr><th>Owner</th><th>Container</th><th>Starts from snapshot</th></tr></thead>
          <tbody><tr v-for="o in recovered.owners" :key="o.owner">
            <td>{{ o.owner }}</td><td>{{ o.container }}</td><td>{{ o.snapshot || 'none: starts empty' }}</td></tr></tbody>
        </table>
      </div>
    </template>
  </div>`,
};

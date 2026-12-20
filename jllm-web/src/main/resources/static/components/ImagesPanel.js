import {onMounted, reactive, ref} from '../vendor/vue.esm-browser.prod.js';
import {api, put} from '../api.js';
import {toast} from '../store.js';

/**
 * The container images roles may use for their sandbox. Each entry has a name, an image, an optional digest and a mode:
 * isolated (hardened profile, for docker-isolated roles) or exposed (standard profile with network, for docker-open
 * roles). A role picks entries by name in its Sandbox section and has a default. An entry without a digest is a bare
 * tag, which can move: the panel warns. Admins only.
 */
export default {
  emits: ['changed'],
  setup(_, {emit}) {
    const state = ref(null);
    const form = reactive({images: [], scriptImage: '', dirty: false});
    const guard = fn => async (...a) => { try { return await fn(...a); } catch (e) { toast(e.message, 'error'); } };
    const fill = s => {
      state.value = s;
      form.images = (s.images || []).map(i => ({name: i.name, image: i.image, digest: i.digest || '', mode: i.mode, roles: i.roles || []}));
      form.scriptImage = s.scriptImage || '';
      form.dirty = false;
    };
    const load = guard(async () => { fill(await api('/api/admin/sandbox/images')); });
    const touch = () => { form.dirty = true; };
    const add = () => { form.images.push({name: '', image: '', digest: '', mode: 'isolated', roles: []}); touch(); };
    const remove = i => { form.images.splice(i, 1); touch(); };
    // a bare tag (no digest field, none inside the image) can move under the admin's feet
    const bare = i => !i.digest.trim() && !i.image.includes('@sha256:');
    const scriptBare = () => !!form.scriptImage.trim() && !form.scriptImage.includes('@sha256:');
    const save = guard(async () => {
      fill(await put('/api/admin/sandbox/images', {images: form.images.map(i => ({
        name: i.name.trim(), image: i.image.trim(), digest: i.digest.trim() || null, mode: i.mode})),
        scriptImage: form.scriptImage.trim() || null}));
      toast('Images saved; they apply to containers started from now on', 'success');
      emit('changed');
    });
    onMounted(load);
    return {state, form, touch, add, remove, bare, scriptBare, save};
  },
  template: `
  <div class="images-panel">
    <p v-if="!state" class="spinner"></p>
    <template v-else>
      <p class="muted">Allowed container images. A role (Roles tab, Sandbox) picks one or several and a default; users cannot
        switch image in a chat. <b>Isolated</b> images run in the hardened profile (no network unless the role grants it),
        <b>exposed</b> images in the standard profile with network. The image must provide <code>python</code> 3 and
        <code>sh</code>. Prefer a <b>digest</b> (<code>sha256:</code> and 64 hex digits, from <code>docker pull</code>): a tag
        can be moved to other content. Without a role image the server's default image (pinned by digest) is used.</p>
      <p v-if="!state.editable" class="banner banner-info">Read-only: no settings store.</p>
      <fieldset :disabled="!state.editable">
        <legend>Images</legend>
        <div v-for="(i, n) in form.images" :key="n" class="form-row">
          <div class="field-sm"><label :for="'im-name-' + n">Name</label>
            <input :id="'im-name-' + n" type="text" v-model="i.name" placeholder="python-tools" @input="touch" /></div>
          <div class="field-sm"><label :for="'im-image-' + n">Image</label>
            <input :id="'im-image-' + n" type="text" v-model="i.image" placeholder="python:3.12-slim" @input="touch" /></div>
          <div class="field-sm"><label :for="'im-digest-' + n">Digest (optional)</label>
            <input :id="'im-digest-' + n" type="text" v-model="i.digest" placeholder="sha256:..." @input="touch" /></div>
          <div class="field-sm"><label :for="'im-mode-' + n">Mode</label>
            <select :id="'im-mode-' + n" v-model="i.mode" @change="touch">
              <option value="isolated">isolated (hardened)</option>
              <option value="exposed">exposed (network)</option>
            </select></div>
          <button class="btn-danger" @click="remove(n)" :disabled="i.roles.length"
                  :title="i.roles.length ? 'Used by: ' + i.roles.join(', ') : ''">Remove</button>
          <p v-if="bare(i) && i.image.trim()" class="banner banner-error">No digest: the tag <code>{{ i.image }}</code> can
            be moved to other content. Pin it with a digest.</p>
        </div>
        <div class="form-row">
          <button @click="add">Add image</button>
          <button :disabled="!form.dirty" @click="save">Save</button>
        </div>
        <div class="form-row">
          <div class="field-sm"><label for="im-script">Script image (run_js, container strategy)</label>
            <input id="im-script" type="text" v-model="form.scriptImage" placeholder="empty: the chat's sandbox container" @input="touch" /></div>
        </div>
        <p class="muted small">Empty: scripts run in the chat's sandbox container. Set: scripts run in a dedicated container started
          from this image (same scope, hardening and limits as the sandbox, no workspace), which must contain
          <code>/opt/jllm/jsrunner/jsrun</code> and <code>jskill</code> (build it from <code>docker/sandbox/jsrunner</code>); if it is missing or
          unavailable the scripts fail, they never run elsewhere. Saved with the list, applies to the next script.</p>
        <p v-if="scriptBare()" class="banner banner-error">No digest: the tag <code>{{ form.scriptImage }}</code> can be moved to
          other content. Pin it with <code>@sha256:...</code>.</p>
      </fieldset>
    </template>
  </div>`,
};

import {onMounted, reactive, ref} from '../vendor/vue.esm-browser.prod.js';
import {api, put} from '../api.js';
import {toast} from '../store.js';

/**
 * Where the workspaces of the sandbox containers are kept: the snapshot store (a local folder, an S3-compatible bucket
 * or a restic repository), its retention and whether a snapshot is taken after each step that may change files.
 * Secrets are env:NAME references; the encryption key is the server's JLLM_SNAPSHOT_KEY and is never shown. Admins only.
 */
export default {
  setup() {
    const state = ref(null);
    const form = reactive({
      backend: 'local', localPath: '',
      s3: {endpoint: '', region: '', bucket: '', prefix: '', accessKey: '', secretKey: '', sessionToken: '', pathStyle: true},
      restic: {repository: '', command: '', env: ''},
      keepLast: 50, maxAgeDays: 30, perStep: true, copyLatest: true, dirty: false,
    });
    const guard = fn => async (...a) => { try { return await fn(...a); } catch (e) { toast(e.message, 'error'); } };
    const fill = s => {
      state.value = s;
      const c = s.settings || {};
      form.backend = c.backend || 'local';
      form.localPath = (c.local && c.local.path) || '';
      const s3 = c.s3 || {};
      Object.assign(form.s3, {endpoint: s3.endpoint || '', region: s3.region || '', bucket: s3.bucket || '',
        prefix: s3.prefix || '', accessKey: s3.accessKey || '', secretKey: s3.secretKey || '',
        sessionToken: s3.sessionToken || '', pathStyle: s3.pathStyle !== false});
      const r = c.restic || {};
      form.restic.repository = r.repository || '';
      form.restic.command = (r.command || []).join(' ');
      form.restic.env = Object.entries(r.env || {}).map(([k, v]) => k + '=' + v).join('\n');
      form.keepLast = (c.retention && c.retention.keepLast) ?? 50;
      form.maxAgeDays = (c.retention && c.retention.maxAgeDays) ?? 30;
      form.perStep = c.perStep !== false;
      form.dirty = false;
    };
    const load = guard(async () => { fill(await api('/api/admin/sandbox/snapshots')); });
    const touch = () => { form.dirty = true; };
    const settings = () => {
      const out = {backend: form.backend, retention: {keepLast: Number(form.keepLast), maxAgeDays: Number(form.maxAgeDays)},
        perStep: form.perStep};
      if (form.localPath.trim()) out.local = {path: form.localPath.trim()};
      if (form.backend === 's3') {
        const s = {};
        for (const k of ['endpoint', 'region', 'bucket', 'prefix', 'accessKey', 'secretKey', 'sessionToken']) {
          if (form.s3[k].trim()) s[k] = form.s3[k].trim();
        }
        s.pathStyle = form.s3.pathStyle;
        out.s3 = s;
      }
      if (form.backend === 'restic') {
        const env = {};
        for (const line of form.restic.env.split('\n')) {
          const i = line.indexOf('=');
          if (i > 0) env[line.slice(0, i).trim()] = line.slice(i + 1).trim();
        }
        out.restic = {repository: form.restic.repository.trim(), env};
        if (form.restic.command.trim()) out.restic.command = form.restic.command.trim().split(/\s+/);
      }
      return out;
    };
    const save = guard(async () => {
      const r = await put('/api/admin/sandbox/snapshots', {settings: settings(), copyLatest: form.copyLatest});
      fill(r);
      toast('Snapshot store saved' + (r.copied ? '; the newest workspace of ' + r.copied + ' owner(s) copied' : ''), 'success');
    });
    onMounted(load);
    return {state, form, touch, save, load};
  },
  template: `
  <div class="snapshots">
    <p v-if="!state" class="spinner"></p>
    <template v-else>
      <p class="muted">The workspaces of the sandbox containers are kept as snapshots, encrypted on this server before they
        are stored: after each step that may change files (an edit, a shell command) and when a container is backed up.
        A new container starts from the newest one, on any node. Every node must reach the same store: a <b>local</b>
        folder only when every node mounts it; otherwise an <b>S3</b>-compatible bucket (AWS, MinIO, R2, Wasabi) or a
        <b>restic</b> repository. Secrets are <code>env:NAME</code> references. The encryption key is the server's
        <code>{{ state.keyEnv }}</code> (32 random bytes in base64); S3 and restic need it.</p>
      <p :class="['banner', state.ok ? 'banner-info' : 'banner-error']">
        Store in force: <b>{{ state.backend }}</b> — {{ state.ok ? 'answers' : 'does not answer: ' + state.error }}.
        Key: {{ state.keyFromEnv ? state.keyEnv + ' is set' : 'not set (a local store keeps a generated key next to the chats)' }}.
      </p>
      <p v-if="!state.editable" class="banner banner-info">Read-only: no settings store.</p>
      <fieldset :disabled="!state.editable">
        <legend>Store</legend>
        <div class="form-row">
          <div class="field-sm"><label for="sn-backend">Backend</label>
            <select id="sn-backend" v-model="form.backend" @change="touch">
              <option value="local">local folder</option>
              <option value="s3">S3-compatible</option>
              <option value="restic">restic</option>
            </select></div>
          <div v-if="form.backend === 'local'" class="field-sm"><label for="sn-path">Folder</label>
            <input id="sn-path" type="text" v-model="form.localPath" placeholder="default: .snapshots under the chats directory" @input="touch" /></div>
        </div>
        <div v-if="form.backend === 's3'" class="form-row">
          <div class="field-sm"><label for="sn-ep">Endpoint</label>
            <input id="sn-ep" type="text" v-model="form.s3.endpoint" placeholder="https://s3.eu-west-1.amazonaws.com" @input="touch" /></div>
          <div class="field-sm"><label for="sn-region">Region</label>
            <input id="sn-region" type="text" v-model="form.s3.region" placeholder="us-east-1" @input="touch" /></div>
          <div class="field-sm"><label for="sn-bucket">Bucket</label>
            <input id="sn-bucket" type="text" v-model="form.s3.bucket" @input="touch" /></div>
          <div class="field-sm"><label for="sn-prefix">Prefix</label>
            <input id="sn-prefix" type="text" v-model="form.s3.prefix" placeholder="jllm/" @input="touch" /></div>
          <div class="field-sm"><label for="sn-ak">Access key</label>
            <input id="sn-ak" type="text" v-model="form.s3.accessKey" placeholder="env:AWS_ACCESS_KEY_ID" @input="touch" /></div>
          <div class="field-sm"><label for="sn-sk">Secret key</label>
            <input id="sn-sk" type="text" v-model="form.s3.secretKey" placeholder="env:AWS_SECRET_ACCESS_KEY" @input="touch" /></div>
          <div class="field-sm"><label for="sn-st">Session token</label>
            <input id="sn-st" type="text" v-model="form.s3.sessionToken" placeholder="env:AWS_SESSION_TOKEN (optional)" @input="touch" /></div>
          <label class="tp-check"><input type="checkbox" v-model="form.s3.pathStyle" @change="touch" /> Path-style URLs (MinIO)</label>
        </div>
        <div v-if="form.backend === 'restic'" class="form-row">
          <div class="field-sm"><label for="sn-repo">Repository</label>
            <input id="sn-repo" type="text" v-model="form.restic.repository" placeholder="s3:https://host/bucket/jllm or /srv/restic" @input="touch" /></div>
          <div class="field-sm"><label for="sn-cmd">Command</label>
            <input id="sn-cmd" type="text" v-model="form.restic.command" placeholder="restic" @input="touch" /></div>
          <div class="field-sm"><label for="sn-env">Environment (NAME=value, one per line)</label>
            <textarea id="sn-env" rows="3" v-model="form.restic.env" placeholder="AWS_ACCESS_KEY_ID=env:RESTIC_AK" @input="touch"></textarea></div>
        </div>
      </fieldset>
      <fieldset :disabled="!state.editable">
        <legend>Snapshots</legend>
        <div class="form-row">
          <label class="tp-check"><input type="checkbox" v-model="form.perStep" @change="touch" /> After each step that may change files</label>
          <div class="field-sm"><label for="sn-keep">Keep per workspace</label>
            <input id="sn-keep" type="number" min="0" v-model="form.keepLast" @input="touch" /></div>
          <div class="field-sm"><label for="sn-age">Days kept</label>
            <input id="sn-age" type="number" min="0" v-model="form.maxAgeDays" @input="touch" /></div>
          <label class="tp-check" title="When the store changes: copy the newest workspace of every chat and user into the new one">
            <input type="checkbox" v-model="form.copyLatest" /> Copy the newest workspaces into a new store</label>
          <button :disabled="!form.dirty" @click="save">Save</button>
        </div>
        <p class="muted">The newest snapshot of a workspace is always kept; 0 means no limit.</p>
      </fieldset>
    </template>
  </div>`,
};

import {computed, onMounted, onUnmounted, reactive, ref} from '../vendor/vue.esm-browser.prod.js';
import {api, del, post, put} from '../api.js';
import {toast} from '../store.js';

const SECTIONS = [['settings', 'Settings, agents, instructions'], ['roles', 'Roles'], ['users', 'Users'], ['skills', 'Skills'],
  ['plugin-storage', 'Plugin storage']];
const enc = encodeURIComponent;
const size = n => n >= 1073741824 ? (n / 1073741824).toFixed(1) + ' GB' : n >= 1048576 ? (n / 1048576).toFixed(1) + ' MB' : Math.ceil(n / 1024) + ' KB';

/**
 * Backup and maintenance (/api/admin/backup, /backups, /restore, /maintenance): take a backup (download or keep on the
 * server), list the server backups, validate an archive (dry run, nothing written), restore it (typed confirmation,
 * progress), and switch the maintenance mode by hand. An archive restores only into the store kind it was taken from.
 */
export default {
  setup() {
    const opts = reactive({sections: SECTIONS.map(s => s[0]), includeChats: false, includeFiles: false, includeSecrets: false, encryptArchive: false, passphrase: ''});
    const maint = ref({mode: 'OFF'});
    const maintMessage = ref('');
    const list = ref({backups: [], dir: '', storeKind: ''});
    const source = ref('');
    const report = ref(null);
    const task = ref(null);
    const restoreOpts = reactive({mode: 'replace', leaveMaintenance: true, passphrase: '', skip: [], confirm: ''});
    const busy = ref(false);
    let timer = null;
    const guard = fn => async (...a) => { busy.value = true; try { return await fn(...a); } catch (e) { toast(e.message, 'error'); } finally { busy.value = false; } };
    const loadMaint = async () => { maint.value = await api('/api/admin/maintenance'); };
    const loadList = async () => { list.value = await api('/api/admin/backups'); };
    const refresh = guard(async () => { await Promise.all([loadMaint(), loadList()]); });

    const needsPassphrase = computed(() => opts.includeSecrets || opts.encryptArchive);
    const secretsOk = computed(() => !needsPassphrase.value || opts.passphrase.length >= 8);
    const body = () => ({sections: opts.sections, includeChats: opts.includeChats, includeFiles: opts.includeFiles,
      includeSecrets: opts.includeSecrets, encryptArchive: opts.encryptArchive, passphrase: needsPassphrase.value ? opts.passphrase : null});

    const download = guard(async () => {
      const r = await fetch('/api/admin/backup', {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body())});
      if (!r.ok) { let m = 'HTTP ' + r.status; try { m = (await r.json()).error || m; } catch (e) { /* not json */ } throw new Error(m); }
      const url = URL.createObjectURL(await r.blob());
      const a = document.createElement('a');
      a.href = url; a.download = opts.encryptArchive ? 'jllm-backup.zip.enc' : 'jllm-backup.zip';
      document.body.appendChild(a); a.click(); a.remove();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
      toast('Backup downloaded', 'success');
    });
    const keepOnServer = guard(async () => { const i = await post('/api/admin/backups', body()); toast('Backup ' + i.id + ' written', 'success'); await loadList(); });
    const removeBackup = guard(async b => {
      if (!confirm('Delete the backup ' + b.id + '?')) return;
      await del('/api/admin/backups/' + enc(b.id)); await loadList();
    });

    const query = () => '?mode=' + enc(restoreOpts.mode) + restoreOpts.skip.map(s => '&skip=' + enc(s)).join('');
    const headers = () => restoreOpts.passphrase ? {'X-Backup-Passphrase': restoreOpts.passphrase} : {};
    const validateServer = guard(async b => {
      const r = await fetch('/api/admin/restore/validate' + query() + '&source=' + enc(b.id), {method: 'POST', headers: headers()});
      const j = await r.json();
      if (!r.ok) throw new Error(j.error || 'HTTP ' + r.status);
      source.value = j.source; report.value = j.report; restoreOpts.confirm = '';
    });
    const validateUpload = guard(async ev => {
      const f = ev.target.files[0];
      if (!f) return;
      const r = await fetch('/api/admin/restore/validate' + query(), {method: 'POST', headers: headers(), body: f});
      const j = await r.json();
      if (!r.ok) throw new Error(j.error || 'HTTP ' + r.status);
      source.value = j.source; report.value = j.report; restoreOpts.confirm = '';
      ev.target.value = '';
    });
    const poll = async () => {
      if (!task.value || !['RUNNING'].includes(task.value.state)) return;
      try { task.value = await api('/api/admin/restore/' + enc(task.value.id)); } catch (e) { /* retry */ }
      if (task.value.state !== 'RUNNING') await refresh();
    };
    const restore = guard(async () => {
      task.value = await post('/api/admin/restore', {source: source.value, mode: restoreOpts.mode, leaveMaintenance: restoreOpts.leaveMaintenance,
        passphrase: restoreOpts.passphrase || null, skip: restoreOpts.skip, confirm: restoreOpts.confirm});
      restoreOpts.confirm = '';
    });
    const setMaint = guard(async on => {
      maint.value = await put('/api/admin/maintenance', {mode: on ? 'on' : 'off', message: maintMessage.value || null});
      toast('Maintenance ' + (on ? 'entering' : 'off'), 'success');
    });
    const hasSection = n => report.value && report.value.sections.some(s => s.section === n);
    onMounted(() => { refresh().catch(() => {}); timer = setInterval(() => { poll().catch(() => {}); loadMaint().catch(() => {}); }, 2000); });
    onUnmounted(() => clearInterval(timer));
    return {SECTIONS, opts, maint, maintMessage, list, source, report, task, restoreOpts, busy, secretsOk, needsPassphrase, download, keepOnServer, removeBackup,
      validateServer, validateUpload, restore, setMaint, refresh, size, hasSection, enc};
  },
  template: `
  <div class="backup-panel">
    <h3>Maintenance mode</h3>
    <p class="muted small">While it is on, only administrators are served (everyone else gets 503) and <code>/api/health/ready</code> says not ready.</p>
    <div class="form-row">
      <span>State: <strong>{{ maint.mode }}</strong><span v-if="maint.message"> · {{ maint.message }}</span></span>
      <input type="text" v-model="maintMessage" placeholder="Message for the users" maxlength="500" aria-label="Maintenance message" />
      <button class="btn-sm" :disabled="busy || maint.mode !== 'OFF'" @click="setMaint(true)">Enter maintenance</button>
      <button class="btn-sm" :disabled="busy || maint.mode === 'OFF'" @click="setMaint(false)">Leave maintenance</button>
    </div>

    <h3>Backup</h3>
    <fieldset>
      <legend>Sections</legend>
      <label v-for="s in SECTIONS" :key="s[0]"><input type="checkbox" :value="s[0]" v-model="opts.sections" /> {{ s[1] }}</label>
      <label><input type="checkbox" v-model="opts.includeChats" /> Chats and their history</label>
      <label><input type="checkbox" v-model="opts.includeFiles" /> Files: workspaces, uploads, container workspaces (can be large)</label>
      <label><input type="checkbox" v-model="opts.includeSecrets" /> Secrets (user tokens), encrypted with a passphrase</label>
      <label><input type="checkbox" v-model="opts.encryptArchive" /> Encrypt the whole archive with the passphrase (chats and files too; a restore needs it)</label>
      <input v-if="needsPassphrase" type="password" v-model="opts.passphrase" minlength="8" autocomplete="new-password"
             placeholder="Passphrase (8+ characters; not recoverable)" aria-label="Backup passphrase" />
    </fieldset>
    <div class="form-row">
      <button class="btn-primary" :disabled="busy || !secretsOk || !opts.sections.length" @click="download">Download backup</button>
      <button class="btn-sm" :disabled="busy || !secretsOk || !opts.sections.length" @click="keepOnServer">Keep on the server</button>
      <button class="btn-sm" @click="refresh">Refresh</button>
    </div>

    <h3>Backups on the server</h3>
    <p class="muted small">Folder <code>{{ list.dir }}</code>, store kind <code>{{ list.storeKind }}</code>. The oldest go beyond <code>jllm.backup.keep</code>.</p>
    <table class="grid" v-if="list.backups.length">
      <thead><tr><th>Id</th><th>Taken</th><th>Size</th><th>Sections</th><th></th></tr></thead>
      <tbody>
        <tr v-for="b in list.backups" :key="b.id">
          <td><code>{{ b.id }}</code></td>
          <td>{{ b.createdAt || '' }} <small v-if="b.createdBy">by {{ b.createdBy }}</small></td>
          <td>{{ size(b.bytes) }}</td>
          <td><span v-if="b.error" class="error">{{ b.error }}</span><span v-else-if="b.encrypted">encrypted archive: validate with the passphrase to see what it holds</span><span v-else>{{ b.sections.join(', ') }} ({{ b.storeKind }})</span></td>
          <td>
            <a class="btn-sm" :href="'/api/admin/backups/' + enc(b.id)" download>Download</a>
            <button class="btn-sm" :disabled="busy || b.error" @click="validateServer(b)">Validate</button>
            <button class="btn-sm" :disabled="busy" @click="removeBackup(b)">Delete</button>
          </td>
        </tr>
      </tbody>
    </table>
    <p v-else class="muted">No backup on the server.</p>

    <h3>Restore</h3>
    <div class="form-row">
      <label>Mode
        <select v-model="restoreOpts.mode"><option value="replace">replace (the archive is the truth)</option><option value="merge">merge (add and overwrite, no deletes)</option></select>
      </label>
      <label>Skip <select multiple v-model="restoreOpts.skip" size="3" aria-label="Sections to skip">
        <option v-for="n in ['chats', 'files', 'secrets', 'plugin-storage', 'skills']" :key="n" :value="n">{{ n }}</option></select></label>
      <input type="password" v-model="restoreOpts.passphrase" autocomplete="off" placeholder="Passphrase of the archive (encrypted archive or secrets)" aria-label="Archive passphrase" />
      <label class="btn-sm">Upload an archive to validate <input type="file" accept=".zip,.enc,application/zip,application/octet-stream" @change="validateUpload" /></label>
    </div>
    <div v-if="report" class="card">
      <p>Archive <code>{{ source }}</code> from a <strong>{{ report.archiveStoreKind }}</strong> store, taken {{ report.createdAt }} by {{ report.createdBy }}
        (version {{ report.appVersion }}), {{ size(report.archiveBytes) }}<span v-if="report.filesBytes"> (files {{ size(report.filesBytes) }})</span>.
        This instance: <strong>{{ report.storeKind }}</strong>. SHA-256 <code>{{ report.sha256 }}</code></p>
      <p v-if="report.encrypted && !report.ok" class="muted">This archive is encrypted: enter its passphrase above and validate again.</p>
      <p v-for="e in report.errors" :key="e" class="error" role="alert">{{ e }}</p>
      <p v-for="w in report.warnings" :key="w" class="muted">{{ w }}</p>
      <table class="grid" v-if="report.sections.length">
        <thead><tr><th>Section</th><th>In archive</th><th>Added</th><th>Replaced</th><th>Removed</th><th>Unchanged</th></tr></thead>
        <tbody><tr v-for="s in report.sections" :key="s.section"><td>{{ s.section }}</td><td>{{ s.inArchive }}</td><td>{{ s.added }}</td>
          <td>{{ s.replaced }}</td><td>{{ s.removed }}</td><td>{{ s.unchanged }}</td></tr></tbody>
      </table>
      <div v-if="report.ok" class="form-row">
        <label><input type="checkbox" v-model="restoreOpts.leaveMaintenance" /> Leave maintenance when done</label>
        <input type="text" v-model="restoreOpts.confirm" placeholder="Type RESTORE to confirm" aria-label="Type RESTORE to confirm" />
        <button class="btn-primary" :disabled="busy || restoreOpts.confirm !== 'RESTORE' || (task && task.state === 'RUNNING')" @click="restore">Restore</button>
      </div>
    </div>
    <div v-if="task" class="card" role="status">
      <p>Restore <strong>{{ task.state }}</strong> · {{ task.step }}<span v-if="task.message"> · {{ task.message }}</span></p>
      <p v-if="task.rollbackPoint" class="muted small">Rollback point <code>{{ task.rollbackPoint }}</code> in the server backups.</p>
    </div>
  </div>`,
};

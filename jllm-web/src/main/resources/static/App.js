import {computed, onMounted, onUnmounted, ref} from './vendor/vue.esm-browser.prod.js';
import {api, post} from './api.js';
import {contentWarningText, continueOffer, dismissContentWarnings, dismissOffer, dismissToast, init, newChat, shortId,
  store, toast} from './store.js';
import SignIn from './components/SignIn.js';
import SessionList from './components/SessionList.js';
import ChatToolbar from './components/ChatToolbar.js';
import MessageStream from './components/MessageStream.js';
import ChatComposer from './components/ChatComposer.js';
import ApprovalDialog from './components/ApprovalDialog.js';
import FilesPanel from './components/FilesPanel.js';
import HistoryPanel from './components/HistoryPanel.js';
import ForcedPassword from './components/ForcedPassword.js';
import SettingsPanel from './components/SettingsPanel.js';
import AdminPanel from './components/AdminPanel.js';
import WorkflowsPanel from './components/WorkflowsPanel.js';
import SkillsPanel from './components/SkillsPanel.js';
import FlowsPanel from './components/FlowsPanel.js';
import TasksPanel from './components/TasksPanel.js';
import LegalPanel from './components/LegalPanel.js';
import PluginPage from './components/PluginPage.js';
import {initWorkflows, workflows} from './workflows.js';

const TABS = [['chat', 'Chat'], ['files', 'Files'], ['history', 'History']];

export default {
  components: { ForcedPassword, SignIn, SessionList, ChatToolbar, MessageStream, ChatComposer, ApprovalDialog, FilesPanel, HistoryPanel,
    SettingsPanel, AdminPanel, WorkflowsPanel, SkillsPanel, FlowsPanel, TasksPanel, LegalPanel, PluginPage },
  setup() {
    // undefined: checking; null: signed out (show the picker); otherwise the signed-in user
    const me = ref(undefined);
    // chat | settings | skills | flows | tasks | runs | admin | plugin:<id>; the chat view stays mounted underneath
    const view = ref('chat');
    const focusRun = ref(null);
    // the pages of the loaded plugins, each with an entry in the navigation: {id, label, icon, url}
    const pluginPages = ref([]);
    const pluginPage = computed(() => pluginPages.value.find(p => view.value === 'plugin:' + p.id) || null);
    const loadPluginPages = async () => { try { pluginPages.value = await api('/api/plugins'); } catch (e) { pluginPages.value = []; } };
    // the maintenance mode, polled: a banner for everyone while it is entering or on
    const maint = ref(null);
    let maintTimer = null;
    const loadMaint = async () => { try { const m = await api('/api/maintenance'); maint.value = m.mode === 'OFF' ? null : m; } catch (e) { /* keep the last state */ } };
    // where to report abuse (jllm.web.abuseContact), in the footer
    const abuse = ref(null);
    onMounted(async () => { try { abuse.value = (await api('/api/auth/config')).abuseContact || null; } catch (e) { /* no footer */ } });
    // legal pages (jllm.web.legal.enabled): links in the footer, and a blocking accept screen until the current text is accepted
    const legal = ref(null);
    const legalAccept = ref(false);
    const legalOpen = ref(false);
    const loadLegal = async () => { try { const l = await api('/api/legal'); legal.value = l.enabled ? l : null; } catch (e) { /* no legal pages */ } };
    const checkLegal = async () => {
      await loadLegal();
      if (!legal.value) { legalAccept.value = false; return false; }
      try { legalAccept.value = !!(await api('/api/me/legal')).required; } catch (e) { legalAccept.value = false; }
      return legalAccept.value;
    };
    onMounted(loadLegal);
    const onLegalRequired = () => { if (me.value) checkLegal().catch(() => {}); };
    onMounted(() => window.addEventListener('jllm-legal-required', onLegalRequired));
    onUnmounted(() => window.removeEventListener('jllm-legal-required', onLegalRequired));
    async function onLegalAccepted() {
      legalAccept.value = false;
      await start();
    }
    // a general feedback box (POST /api/feedback)
    const fb = ref({open: false, text: '', busy: false});
    async function sendFeedback() {
      if (!fb.value.text.trim()) return;
      fb.value.busy = true;
      try {
        await post('/api/feedback', {kind: 'general', comment: fb.value.text.trim()});
        toast('Thank you, your feedback was sent', 'success');
        fb.value = {open: false, text: '', busy: false};
      } catch (e) { toast(e.message, 'error'); fb.value.busy = false; }
    }
    onMounted(() => { loadMaint().catch(() => {}); maintTimer = setInterval(loadMaint, 30000); });
    onUnmounted(() => clearInterval(maintTimer));
    // a default or one-time password: only the full-screen change form is reachable
    const forced = computed(() => !!(me.value && me.value.defaultPassword));
    const onRequired = () => { if (me.value) me.value = { ...me.value, defaultPassword: true }; };
    onMounted(() => window.addEventListener('jllm-password-change-required', onRequired));
    onUnmounted(() => window.removeEventListener('jllm-password-change-required', onRequired));
    onMounted(async () => {
      try {
        me.value = await api('/api/me');
        if (!(await checkLegal())) await start();
      } catch (e) {
        me.value = null;
      }
    });
    async function onSignedIn(user) {
      me.value = user;
      if (!(await checkLegal())) await start();
    }
    // A user on the default password is refused everything but the password change: send them there, load the
    // chats only once the password is changed.
    async function start() {
      if (me.value && me.value.defaultPassword) return;
      if (legalAccept.value) return;
      await init();
      initWorkflows();
      loadPluginPages();
    }
    function show(v) { view.value = view.value === v ? 'chat' : v; }
    function onStarted(run) {
      focusRun.value = run.runId; view.value = 'runs';
      toast('Started ' + run.flow + ' (' + String(run.runId).slice(0, 8) + '): ' + run.status, 'success');
    }
    async function onPasswordChanged() {
      if (!me.value) return;
      me.value = { ...me.value, defaultPassword: false };
      view.value = 'chat';
      await start();
    }
    async function signOut() {
      await post('/api/logout', {});
      location.reload();
    }
    function onKey(e) {
      const i = TABS.findIndex(t => t[0] === store.tab);
      const n = e.key === 'ArrowRight' ? i + 1 : e.key === 'ArrowLeft' ? i - 1 : null;
      if (n === null) return;
      store.tab = TABS[(n + TABS.length) % TABS.length][0];
      e.preventDefault();
    }
    return { pluginPages, pluginPage, contentWarningText, dismissContentWarnings, dismissToast, focusRun, onStarted, workflows, store, TABS, onKey, continueOffer, dismissOffer, newChat, shortId, me, onSignedIn, signOut, view, show,
      onPasswordChanged, forced, maint, abuse, legal, legalAccept, legalOpen, onLegalAccepted, signOutLegal: signOut, fb, sendFeedback };
  },
  template: `
  <header>
    <h1><span class="logo">⬡</span> jllm</h1>
    <span v-if="forced" class="whoami">{{ me.name }} <button class="btn-sm" @click="signOut">Sign out</button></span>
    <span v-else-if="me" class="whoami">{{ me.name }} <small>({{ me.role }})</small>
      <button v-if="view !== 'chat'" class="btn-sm" @click="view = 'chat'">Chats</button>
      <button class="btn-sm" :class="{ active: view === 'settings' }" @click="show('settings')">Settings</button>
      <button class="btn-sm" :class="{ active: view === 'skills' }" @click="show('skills')">Skills</button>
      <button v-if="workflows.available" class="btn-sm" :class="{ active: view === 'flows' }"
              @click="show('flows')">Flows</button>
      <button v-if="workflows.available" class="btn-sm" :class="{ active: view === 'tasks' }"
              @click="show('tasks')">Tasks</button>
      <button v-if="workflows.available" class="btn-sm" :class="{ active: view === 'runs' }"
              @click="focusRun = null; show('runs')">Runs<span v-if="workflows.count" class="wf-badge"
              :aria-label="workflows.count + ' waiting'">{{ workflows.count }}</span></button>
      <button v-for="p in pluginPages" :key="p.id" class="btn-sm" :class="{ active: view === 'plugin:' + p.id }"
              @click="show('plugin:' + p.id)"><span v-if="p.icon" class="plugin-icon" aria-hidden="true">{{ p.icon }}</span>{{ p.label }}</button>
      <button v-if="me.role === 'admin'" class="btn-sm" :class="{ active: view === 'admin' }"
              @click="show('admin')">Administration</button>
      <button class="btn-sm" @click="signOut">Sign out</button></span>
  </header>
  <div v-if="maint" class="banner banner-error maintenance-banner" role="alert">Maintenance mode ({{ maint.mode }}): only administrators are served.
    {{ maint.message || '' }}</div>
  <ForcedPassword v-if="forced" @changed="onPasswordChanged" />
  <LegalPanel v-if="me && !forced && legalAccept && legal" :legal="legal" :accept="true" @accepted="onLegalAccepted" @signout="signOutLegal" />
  <template v-if="!forced && !legalAccept">
  <div v-if="me && store.contentWarnings.length" class="banner banner-error content-warn-banner" role="alert">
    <pre v-for="w in store.contentWarnings" :key="w.file">{{ contentWarningText(w) }}</pre>
    <button class="btn-sm" @click="dismissContentWarnings">Dismiss</button>
  </div>
  <SignIn v-if="me === null" @signed-in="onSignedIn" />
  <SettingsPanel v-if="me && view === 'settings'" :me="me" @password-changed="onPasswordChanged" />
  <AdminPanel v-if="me && me.role === 'admin' && view === 'admin'" :me="me" />
  <SkillsPanel v-if="me && view === 'skills'" :me="me" />
  <FlowsPanel v-if="me && workflows.available && view === 'flows'" :me="me" @started="onStarted" />
  <TasksPanel v-if="me && workflows.available && view === 'tasks'" :me="me" @started="onStarted" />
  <WorkflowsPanel v-if="me && workflows.available && view === 'runs'" :me="me" :focus-run="focusRun" />
  <PluginPage v-if="me && pluginPage" :key="pluginPage.id" :page="pluginPage" />
  <div v-if="me" v-show="view === 'chat'" class="chat-layout">
    <SessionList />
    <section class="chat-main" aria-label="Workspace">
      <div v-if="!store.chatId && store.resumeOffer" class="resume-banner" role="alert">
        Continue <b>{{ store.resumeOffer.title }}</b>
        (<code :title="store.resumeOffer.chatId">{{ shortId(store.resumeOffer.chatId) }}</code>)?
        <button class="btn-primary" @click="continueOffer()">Continue</button>
        <button class="btn-sm" @click="dismissOffer(); newChat()">New chat</button>
      </div>
      <div v-else-if="!store.chatId" class="empty">Create or select a chat to begin.</div>
      <template v-else>
        <div class="tabs" role="tablist" aria-label="Chat views" @keydown="onKey">
          <button v-for="t in TABS" :key="t[0]" role="tab" class="tab" :class="{ active: store.tab === t[0] }"
                  :aria-selected="store.tab === t[0]" :tabindex="store.tab === t[0] ? 0 : -1"
                  @click="store.tab = t[0]">{{ t[1] }}</button>
        </div>
        <div v-show="store.tab === 'chat'" class="tabpane" role="tabpanel">
          <ChatToolbar />
          <MessageStream />
          <div v-if="workflows.count" class="wf-attach" role="status">
            {{ workflows.count }} workflow question{{ workflows.count === 1 ? '' : 's' }} waiting for you
            <button class="btn-sm" @click="focusRun = null; view = 'runs'">Open</button>
          </div>
          <ChatComposer />
        </div>
        <div v-if="store.tab === 'files'" class="tabpane" role="tabpanel"><FilesPanel /></div>
        <div v-if="store.tab === 'history'" class="tabpane" role="tabpanel"><HistoryPanel /></div>
      </template>
    </section>
  </div>
  <ApprovalDialog />
  </template>
  <LegalPanel v-if="legalOpen && legal && !legalAccept" :legal="legal" @close="legalOpen = false" />
  <div v-if="fb.open && me && !legalAccept" class="feedback-box" role="dialog" aria-label="Send feedback">
    <textarea v-model="fb.text" maxlength="2000" rows="4" placeholder="What works, what does not?" aria-label="Feedback"></textarea>
    <button class="btn-primary btn-sm" :disabled="fb.busy || !fb.text.trim()" @click="sendFeedback">Send</button>
    <button class="btn-sm" @click="fb.open = false">Cancel</button>
  </div>
  <footer v-if="abuse || legal || me" class="app-footer muted small">
    <a v-if="abuse" :href="abuse" rel="noopener noreferrer">Report abuse</a>
    <a v-if="legal" href="#" @click.prevent="legalOpen = true"> · Terms, privacy and cookies</a>
    <a v-if="me && !legalAccept" href="#" @click.prevent="fb.open = !fb.open"> · Feedback</a>
  </footer>
  <div id="toast" role="alert" :class="store.toast.text ? ['show', store.toast.type] : ''">
    <span>{{ store.toast.text }}</span>
    <button v-if="store.toast.type === 'error'" class="btn-sm" @click="dismissToast">OK</button>
  </div>
`,
};

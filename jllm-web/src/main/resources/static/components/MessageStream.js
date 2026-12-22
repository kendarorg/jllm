import {nextTick, onBeforeUnmount, onMounted, ref, watch} from '../vendor/vue.esm-browser.prod.js';
import {connectSource, store, toast} from '../store.js';
import {post} from '../api.js';
import {renderMarkdown} from '../markdown.js';

export default {
  setup() {
    const SYMBOL = { run: '…', err: '✕', ok: '✓' };
    const el = ref(null);

    const scrollDown = () => nextTick(() => { if (el.value) el.value.scrollTop = el.value.scrollHeight; });
    // follow new items and finished tool calls
    watch(() => [store.chatId, store.items.length,
      store.items.map(i => i.tools ? i.tools.length + i.tools.filter(t => t.status !== 'run').length : 0).join()],
      scrollDown, { flush: 'post' });
    onMounted(scrollDown);
    // History tab -> Show in Chat: scroll to the n-th user message
    watch(() => [store.focusTurn, store.tab], () => nextTick(() => {
      if (store.focusTurn === null || store.tab !== 'chat' || !el.value) return;
      const m = el.value.querySelectorAll('.msg.user')[store.focusTurn];
      store.focusTurn = null;
      if (m) m.scrollIntoView({ block: 'start' });
    }), { flush: 'post' });

    const running = g => g.tools.filter(t => t.status === 'run').length;
    const failed = g => g.tools.filter(t => t.status === 'err').length;
    const brief = t => JSON.stringify(t.input || {}).slice(0, 100);
    const pretty = t => JSON.stringify(t.input || {}, null, 2);
    // a task (sub-agent) result: one entry per run, status ok | failed | partial | refused | cancelled, maybe a warning
    const SUB_CLASS = { ok: 'status-ok', failed: 'status-err' };
    const subClass = s => SUB_CLASS[s] || 'status-warn';
    const subRuns = t => {
      if (t.name !== 'task' || !t.output) return [];
      try {
        const a = JSON.parse(t.output);
        if (Array.isArray(a)) return a.map(r => ({ status: String(r.status || '?'), warning: r.warning || '' }));
      } catch (e) { /* the event carries a cut output: read the statuses from the text */ }
      return [...t.output.matchAll(/"status"\s*:\s*"(\w+)"/g)].map(m => ({ status: m[1], warning: '' }));
    };
    // a thumb under an answer (POST /api/feedback); one per answer in this page view
    const rated = ref({});
    const rate = async (it, rating) => {
      try {
        await post('/api/feedback', { kind: 'answer', rating, chatId: store.chatId, messageIndex: store.items.indexOf(it) });
        rated.value = { ...rated.value, [it.key]: rating };
        toast('Thanks for the feedback', 'success');
      } catch (e) { toast(e.message, 'error'); }
    };
    // assistant answers are rendered as markdown; `raw` (UI-only, per message, reset on reload) shows the plain text
    const raw = ref({});
    const isAssistant = it => it.kind === 'msg' && typeof it.cls === 'string' && it.cls.includes('assistant');
    const asMarkdown = it => isAssistant(it) && !raw.value[it.key];
    const cache = new Map();   // key -> {text, html}: only the message that changed is parsed again
    const md = it => {
      const c = cache.get(it.key);
      if (c && c.text === it.text) return c.html;
      const html = renderMarkdown(it.text);
      cache.set(it.key, {text: it.text, html});
      return html;
    };
    const toggleRaw = it => { raw.value = { ...raw.value, [it.key]: !raw.value[it.key] }; };
    const toggleLabel = it => raw.value[it.key] ? 'Show as markdown' : 'Show as plain text';
    const copy = async (text, ok) => {
      try {
        await navigator.clipboard.writeText(text);
        toast(ok, 'success');
      } catch (e) { toast('Copy failed: ' + (e && e.message ? e.message : 'clipboard unavailable'), 'error'); }
    };
    // right-click menu on an assistant message (the browser menu stays when text is selected)
    const menu = ref(null);
    const menuEl = ref(null);
    const closeMenu = () => { menu.value = null; };
    const openMenu = (e, it) => {
      if (!isAssistant(it)) return;
      const sel = window.getSelection && window.getSelection();
      if (sel && sel.toString()) return;
      e.preventDefault();
      menu.value = { x: e.clientX, y: e.clientY, it };
      nextTick(() => {
        const m = menuEl.value;
        if (!m) return;
        const r = m.getBoundingClientRect();
        menu.value = { ...menu.value, x: Math.max(0, Math.min(e.clientX, window.innerWidth - r.width - 4)),
          y: Math.max(0, Math.min(e.clientY, window.innerHeight - r.height - 4)) };
        nextTick(() => { const b = menuEl.value && menuEl.value.querySelector('[role=menuitem]'); if (b) b.focus(); });
      });
    };
    const menuKey = e => {
      const items = [...menuEl.value.querySelectorAll('[role=menuitem]')];
      const at = items.indexOf(document.activeElement);
      if (e.key === 'ArrowDown') { e.preventDefault(); items[(at + 1) % items.length].focus(); }
      else if (e.key === 'ArrowUp') { e.preventDefault(); items[(at - 1 + items.length) % items.length].focus(); }
    };
    const menuToggle = () => { const it = menu.value.it; closeMenu(); toggleRaw(it); };
    const menuCopy = () => { const it = menu.value.it; closeMenu(); copy(it.text || '', 'Copied as markdown').catch(() => {}); };
    const onKey = e => { if (e.key === 'Escape' && menu.value) closeMenu(); };
    const onOutside = e => { if (menu.value && !(menuEl.value && menuEl.value.contains(e.target))) closeMenu(); };
    onMounted(() => {
      window.addEventListener('click', onOutside);
      window.addEventListener('contextmenu', onOutside, true);
      window.addEventListener('keydown', onKey);
      window.addEventListener('scroll', closeMenu, true);
      window.addEventListener('resize', closeMenu);
    });
    onBeforeUnmount(() => {
      window.removeEventListener('click', onOutside);
      window.removeEventListener('contextmenu', onOutside, true);
      window.removeEventListener('keydown', onKey);
      window.removeEventListener('scroll', closeMenu, true);
      window.removeEventListener('resize', closeMenu);
    });
    // the Copy button of a rendered code block (event delegation: the html has no handlers)
    const onStreamClick = e => {
      const btn = e.target.closest && e.target.closest('.code-copy');
      if (!btn) return;
      const code = btn.closest('.codeblock') && btn.closest('.codeblock').querySelector('code');
      if (code) copy(code.textContent, 'Code copied').catch(() => {});
    };
    return { raw, isAssistant, asMarkdown, md, toggleRaw, toggleLabel, menu, menuEl, openMenu, menuKey, menuToggle, menuCopy,
      onStreamClick, rated, rate, store, SYMBOL, el, running, failed, brief, pretty, subRuns, subClass, connectSource };
  },
  template: `
  <div class="stream" ref="el" role="log" aria-live="polite" aria-label="Messages" @click="onStreamClick">
    <div v-if="!store.chatId" class="empty">Create or select a chat to begin.</div>
    <template v-for="it in store.items" :key="it.key">
      <div v-if="it.kind === 'msg'" class="msg" :class="[it.cls, {md: asMarkdown(it)}]" @contextmenu="openMenu($event, it)">
        <div v-if="asMarkdown(it)" class="md-body" v-html="md(it)"></div><template v-else>{{ it.text }}</template>
        <button v-if="it.connect" class="btn-sm btn-primary" @click="connectSource(it.connect)">Connect {{ it.connect }}</button>
        <button v-if="isAssistant(it) && it.text" class="btn-sm md-toggle" :class="{active: raw[it.key]}" type="button"
                :aria-label="toggleLabel(it)" :aria-pressed="!!raw[it.key]" :title="toggleLabel(it)" @click="toggleRaw(it)">{{ raw[it.key] ? 'Aa' : 'MD' }}</button>
        <span v-if="it.cls === 'assistant'" class="thumbs">
          <button class="btn-sm" :disabled="!!rated[it.key]" :class="{active: rated[it.key] === 'up'}" aria-label="Good answer" title="Good answer" @click="rate(it, 'up')">👍</button>
          <button class="btn-sm" :disabled="!!rated[it.key]" :class="{active: rated[it.key] === 'down'}" aria-label="Poor answer" title="Poor answer" @click="rate(it, 'down')">👎</button>
        </span></div>
      <details v-else class="toolgroup">
        <summary>Tool calls ({{ it.tools.length }})
          <span v-if="running(it)" class="gstatus-run">… {{ running(it) }} running</span>
          <span v-if="failed(it)" class="gstatus-err">✕ {{ failed(it) }} failed</span>
        </summary>
        <div class="group-body">
          <details v-for="t in it.tools" :key="t.id" class="tool">
            <summary><span :class="'status-' + t.status">{{ SYMBOL[t.status] }}</span> {{ t.name }}
              <span v-if="t.dropped" class="dropped" title="Replaced by a stub in the model's context; shown here for reference">not in context</span>
              <span style="color:var(--text-muted)">{{ brief(t) }}</span>
              <span v-for="(r, i) in subRuns(t)" :key="i" class="subrun" :class="subClass(r.status)"
                    :title="r.warning || ('sub-agent ' + r.status)">{{ r.status }}</span></summary>
            <template v-for="(r, i) in subRuns(t)" :key="'w' + i">
              <div v-if="r.warning" class="sub-warning">⚠ sub-agent {{ i + 1 }} ({{ r.status }}): {{ r.warning }}</div>
            </template>
            <pre class="tin">{{ pretty(t) }}</pre>
            <pre class="tout">{{ t.output }}</pre>
          </details>
        </div>
      </details>
    </template>
    <div v-if="menu" ref="menuEl" class="ctx-menu" role="menu" aria-label="Message actions"
         :style="{left: menu.x + 'px', top: menu.y + 'px'}" @keydown="menuKey">
      <button type="button" role="menuitem" @click="menuToggle">{{ toggleLabel(menu.it) }}</button>
      <button type="button" role="menuitem" @click="menuCopy">Copy as markdown</button>
    </div>
  </div>
`,
};

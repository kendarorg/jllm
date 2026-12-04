import {computed, ref} from '../vendor/vue.esm-browser.prod.js';
import {post} from '../api.js';
import {toast} from '../store.js';
import {renderMarkdown} from '../legal.js';

/**
 * The legal pages (/api/legal; opt-in with jllm.web.legal.enabled): terms, acceptable use, privacy notice, cookies,
 * and the abuse contact. With `accept` the screen blocks the app until the signed-in user accepts the current text
 * (POST /api/me/legal/accept, an audit event with the version and hash); without it the pages are only shown.
 */
export default {
  props: {legal: {type: Object, required: true}, accept: {type: Boolean, default: false}},
  emits: ['accepted', 'close', 'signout'],
  setup(props, {emit}) {
    const current = ref(props.legal.pages && props.legal.pages.length ? props.legal.pages[0].id : null);
    const page = computed(() => (props.legal.pages || []).find(p => p.id === current.value));
    const html = computed(() => renderMarkdown(page.value ? page.value.markdown : ''));
    const busy = ref(false);
    const agree = ref(false);
    const send = async () => {
      busy.value = true;
      try {
        await post('/api/me/legal/accept', {hash: props.legal.hash});
        emit('accepted');
      } catch (e) {
        toast(e.message, 'error');
      } finally {
        busy.value = false;
      }
    };
    return {current, page, html, busy, agree, send, emit};
  },
  template: `
  <section class="legal-panel" :aria-label="accept ? 'Accept the terms' : 'Legal'">
    <h2>{{ accept ? 'Please read and accept' : 'Legal' }}</h2>
    <p v-if="accept" class="muted small">You must accept the current text (version {{ legal.version }}) to continue.</p>
    <div class="tabs" role="tablist" aria-label="Legal pages">
      <button v-for="p in legal.pages" :key="p.id" role="tab" class="tab" :class="{active: current === p.id}"
              :aria-selected="current === p.id" @click="current = p.id">{{ p.title }}</button>
    </div>
    <article class="legal-text" v-html="html"></article>
    <p v-if="legal.abuseContact" class="small"><a :href="legal.abuseContact" rel="noopener noreferrer">Report abuse</a></p>
    <div v-if="accept" class="form-row">
      <label><input type="checkbox" v-model="agree" /> I have read and accept these documents (version {{ legal.version }})</label>
      <button class="btn-primary" :disabled="busy || !agree" @click="send">Accept and continue</button>
      <button class="btn-sm" @click="emit('signout')">Sign out</button>
    </div>
    <div v-else class="form-row"><button class="btn-sm" @click="emit('close')">Close</button></div>
  </section>`,
};

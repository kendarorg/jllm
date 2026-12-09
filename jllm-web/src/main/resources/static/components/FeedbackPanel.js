import {computed, onMounted, ref} from '../vendor/vue.esm-browser.prod.js';
import {api} from '../api.js';
import {toast} from '../store.js';

/** In-app feedback of the users (/api/admin/feedback): thumbs per answer and the general box; CSV export. */
export default {
  setup() {
    const kind = ref('');
    const data = ref(null);
    const load = async () => {
      try { data.value = await api('/api/admin/feedback?limit=500' + (kind.value ? '&kind=' + kind.value : '')); } catch (e) { toast(e.message, 'error'); }
    };
    const csvHref = computed(() => '/api/admin/feedback.csv' + (kind.value ? '?kind=' + kind.value : ''));
    onMounted(load);
    return {kind, data, load, csvHref};
  },
  template: `
  <div class="feedback-panel">
    <h3>Feedback</h3>
    <p class="muted small">Sent by users from the thumbs under an answer and the feedback box. Stored with the user's data (it goes with the user on delete and export). No usage analytics are collected.</p>
    <div class="form-row">
      <select v-model="kind" @change="load" aria-label="Kind"><option value="">All</option><option value="answer">Answers</option><option value="general">General</option></select>
      <button class="btn-sm" @click="load">Refresh</button>
      <a class="btn-sm" :href="csvHref" download>Export CSV</a>
      <span v-if="data" class="muted small">{{ data.total }} entries · {{ data.up }} up · {{ data.down }} down</span>
    </div>
    <table class="admin-table">
      <thead><tr><th>When</th><th>User</th><th>Kind</th><th>Rating</th><th>Chat</th><th>Comment</th></tr></thead>
      <tbody>
        <tr v-for="e in (data ? data.entries : [])" :key="e.id">
          <td>{{ e.at }}</td><td>{{ e.user }}</td><td>{{ e.kind }}</td><td>{{ e.rating === 'up' ? '👍' : e.rating === 'down' ? '👎' : '' }}</td>
          <td><code v-if="e.chatId">{{ e.chatId.slice(0, 8) }}</code><span v-if="e.messageIndex !== undefined"> #{{ e.messageIndex }}</span></td>
          <td>{{ e.comment || '' }}</td>
        </tr>
      </tbody>
    </table>
  </div>`,
};

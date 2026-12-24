import {api, del, openItem, post, put, toast, updateItem, url} from '../../../host.js';

const PLUGIN = 'jllm-workflow-web';
const BASE = '/api/plugins/' + PLUGIN;
const RUNS = PLUGIN + '/runs';

export const wf = {
  flows: () => api(BASE + '/flows'),
  catalog: () => api(BASE + '/catalog'),
  validate: (scope, flow) => post(BASE + '/flows/validate', {scope, flow}),
  flow: (scope, name) => api(`${BASE}/flows/${scope}/${encodeURIComponent(name)}`),
  inputs: (scope, name) => api(`${BASE}/flows/${scope}/${encodeURIComponent(name)}/inputs`),
  save: (scope, flow) => put(`${BASE}/flows/${scope}`, flow),
  remove: (scope, name) => del(`${BASE}/flows/${scope}/${encodeURIComponent(name)}`),
  copy: (name, newName) => post(`${BASE}/flows/${encodeURIComponent(name)}/copy`, {newName}),
  toolSettings: (scope, name) => api(`${BASE}/flows/${scope}/${encodeURIComponent(name)}/tools`),
  setToolSwitches: (scope, name, disabledTools) => put(`${BASE}/flows/${scope}/${encodeURIComponent(name)}/tools`, {disabledTools}),
  taskToolSettings: (scope, name) => api(`${BASE}/tasks/${scope}/${encodeURIComponent(name)}/tools`),
  setTaskToolSwitches: (scope, name, disabledTools) => put(`${BASE}/tasks/${scope}/${encodeURIComponent(name)}/tools`, {disabledTools}),
  tasks: () => api(BASE + '/tasks'),
  task: (scope, name) => api(`${BASE}/tasks/${scope}/${encodeURIComponent(name)}`),
  validateTask: (scope, task) => post(BASE + '/tasks/validate', {scope, task}),
  saveTask: (scope, task) => put(`${BASE}/tasks/${scope}`, task),
  removeTask: (scope, name) => del(`${BASE}/tasks/${scope}/${encodeURIComponent(name)}`),
  runTask: (name, scope, vars, version) => post(`${BASE}/tasks/${encodeURIComponent(name)}/run`, {scope, vars, version}),
  start: (name, scope, input) => post(BASE + '/runs', {name, scope, input}),
  runs: () => api(BASE + '/runs'),
  run: id => api(`${BASE}/runs/${id}`),
  history: id => api(`${BASE}/runs/${id}/history`),
  answer: (id, answer) => post(`${BASE}/runs/${id}/answer`, {answer}),
  request: (id, kind, payload) => post(`${BASE}/runs/${id}/requests`, {kind, payload}),
  cancel: id => post(`${BASE}/runs/${id}/cancel`, {}),
};

/** The number of questions waiting for the signed-in user, in the menu and above the message box of the chat. */
function showWaiting(count) {
  updateItem(RUNS, count
    ? {badge: count, badgeLabel: count + ' waiting', notice: count + ' workflow question' + (count === 1 ? '' : 's') + ' waiting for you'}
    : {badge: null, badgeLabel: null, notice: null});
}

/** Counts the waiting questions again. False while the plugin that runs the flows is off: then no screen is in the menu. */
export async function refreshWaiting() {
  let count = 0, on = true;
  try { count = (await api(BASE + '/waiting')).length; } catch (e) { on = e.status !== 404; }
  for (const item of ['flows', 'tasks', 'runs']) updateItem(PLUGIN + '/' + item, {hidden: !on});
  showWaiting(count);
  return on;
}

/** Says that a run started, and opens it in the Runs screen. */
export function runStarted(run) {
  openItem(RUNS, run.runId);
  toast('Started ' + run.flow + ' (' + String(run.runId).slice(0, 8) + '): ' + run.status, 'success');
}

let es = null;
const listeners = new Set();

/** Calls fn when a run of the user changes; returns the function that stops listening. */
export function onRunChanged(fn) {
  listeners.add(fn);
  return () => listeners.delete(fn);
}

/** Follows the live events of the plugin (a question is waiting, a run changed state). */
export async function initWorkflows() {
  if (!(await refreshWaiting()) || es) return;
  es = new EventSource(url(BASE + '/events'));
  es.addEventListener('waiting', e => {
    try { showWaiting(JSON.parse(e.data).count); } catch (x) { /* ignore */ }
    refreshWaiting();
  });
  es.addEventListener('run', e => {
    let d = null;
    try { d = JSON.parse(e.data); } catch (x) { /* ignore */ }
    listeners.forEach(fn => fn(d));
  });
}

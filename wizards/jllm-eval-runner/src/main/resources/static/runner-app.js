(function () {
    'use strict';

    const { h, createApp, defineComponent, reactive, ref, computed, onMounted, onBeforeUnmount, watch, nextTick } = Vue;
    const MD = window.RunnerMarkdown;

    const hashToken = (location.hash.match(/token=([^&]+)/) || [])[1];
    if (hashToken) {
        sessionStorage.setItem('runnerToken', decodeURIComponent(hashToken));
        history.replaceState(null, '', location.pathname + location.search);
    }
    const token = sessionStorage.getItem('runnerToken') || '';

    async function api(method, path, body) {
        const response = await fetch(path, {
            method: method,
            headers: { 'X-Runner-Token': token, 'Content-Type': 'application/json' },
            body: body === undefined ? undefined : JSON.stringify(body)
        });
        let data = {};
        try {
            data = await response.json();
        } catch (e) {
            data = {};
        }
        if (!response.ok) {
            throw new Error(response.status === 401
                ? 'The runner link is no longer valid: open the link printed in the terminal.'
                : (data.message || data.error || 'HTTP ' + response.status));
        }
        return data;
    }

    const EXIT_CODES = {
        0: 'ok',
        1: 'failed (a task not scored, or an error: see the log)',
        2: 'bad options',
        3: 'unfinished: resume the run from its bench page',
        75: 'usage limit of the provider: resume the run when the quota is back',
        130: 'interrupted'
    };

    const store = reactive({ state: null, job: null, page: 'checks', viewJob: null, error: '', combo: {}, saver: null, activePreset: '' });

    function go(page, extra) {
        store.page = page;
        const bench = store.state && store.state.benches.find(b => 'bench:' + b.id === page);
        if (bench && bench.combo) store.combo[bench.combo] = bench.id;
        if (extra && extra.job) store.viewJob = extra.job;
    }

    const ANSI = /\u001b\[[0-9;?]*[A-Za-z]/g;

    function fmtTime(ms) {
        if (!ms) return '';
        const d = new Date(ms);
        return d.toLocaleString();
    }

    function elapsed(start, end) {
        const s = Math.max(0, Math.round(((end || Date.now()) - start) / 1000));
        const hh = Math.floor(s / 3600), mm = Math.floor((s % 3600) / 60), ss = s % 60;
        return (hh ? hh + 'h ' : '') + (hh || mm ? mm + 'm ' : '') + ss + 's';
    }

    function notice(kind, text) {
        return text ? h('div', { class: 'notice ' + kind }, text) : null;
    }

    function card(title, children) {
        return h('div', { class: 'card' }, [title ? h('h4', title) : null].concat(children));
    }

    function badge(state) {
        return h('span', { class: 'badge ' + state }, state.toLowerCase());
    }

    // ---- bench form

    let datalistSeq = 0;

    const FieldInput = defineComponent({
        props: { field: Object, values: Object, presets: Array, runs: Array, presetValues: Object },
        emits: ['preset'],
        setup(props, { emit }) {
            const listId = 'dl' + (datalistSeq++);
            return () => {
                const f = props.field;
                const v = props.values;
                const label = [h('span', [f.label, RunnerHelp.button(f)]), null];
                if (f.type === 'bool') {
                    return h('label', { class: 'check' }, [
                        h('input', {
                            type: 'checkbox', checked: v[f.key] === 'true',
                            onChange: e => { v[f.key] = e.target.checked ? 'true' : 'false'; }
                        }),
                        f.label,
                        RunnerHelp.button(f)
                    ]);
                }
                if (f.type === 'checks') {
                    const on = (v[f.key] || '').split(',').filter(x => x);
                    return h('div', { class: 'field' }, [label[0]].concat(f.options.map(o => h('label', { class: 'check' }, [
                        h('input', {
                            type: 'checkbox', checked: on.includes(o),
                            onChange: e => { v[f.key] = f.options.filter(x => x === o ? e.target.checked : on.includes(x)).join(','); }
                        }),
                        o
                    ])), [label[1]]));
                }
                let control;
                const fromPreset = props.presetValues && props.presetValues[f.key] !== undefined ? props.presetValues[f.key] : null;
                if (f.type === 'select') {
                    control = h('select', { value: v[f.key], onChange: e => { v[f.key] = e.target.value; } },
                        f.options.map(o => h('option', { value: o }, o !== '' ? o
                            : fromPreset !== null ? '(preset: ' + (fromPreset || 'empty') + ')' : '(default)')));
                } else if (f.type === 'preset') {
                    const names = ['none'].concat(props.presets || []);
                    control = h('div', { class: 'row' }, [
                        h('select', { value: v[f.key] || 'none', onChange: e => { v[f.key] = e.target.value; } },
                            names.map(o => h('option', { value: o }, o === 'none' ? 'none (environment only)' : o))),
                        v[f.key] && v[f.key] !== 'none'
                            ? h('button', { class: 'btn', type: 'button', onClick: () => emit('preset', v[f.key]) }, 'Show')
                            : null
                    ]);
                } else if (f.type === 'run') {
                    const runs = props.runs || [];
                    control = h('select', { value: v[f.key], onChange: e => { v[f.key] = e.target.value; } },
                        [h('option', { value: '' }, '(new run)')].concat(runs.map(r => h('option', { value: r.name },
                            r.name + (r.model ? '  ' + r.model : '') + (r.scored === true ? '  scored' : r.scored === false ? '  not scored' : '')
                            + (r.summary ? '' : '  (no summary)')))));
                } else {
                    const attrs = {
                        type: 'text', value: v[f.key],
                        placeholder: fromPreset !== null ? 'preset: ' + (fromPreset || '(empty)') : (f.placeholder || ''),
                        onInput: e => { v[f.key] = e.target.value; }
                    };
                    if (f.type === 'number' || f.type === 'decimal') attrs.inputmode = 'decimal';
                    if (f.suggestions && f.suggestions.length) attrs.list = listId;
                    control = h('div', { style: 'display:flex;flex-direction:column' }, [
                        h('input', attrs),
                        f.suggestions && f.suggestions.length
                            ? h('datalist', { id: listId }, f.suggestions.map(s => h('option', { value: s })))
                            : null
                    ]);
                }
                return h('label', { class: 'field' }, [label[0], control, label[1]]);
            };
        }
    });

    const BenchPage = defineComponent({
        props: { bench: Object },
        setup(props) {
            const values = reactive(Object.assign({}, props.bench.values));
            const runs = ref([]);
            const preview = ref(null);
            const previewError = ref('');
            const startError = ref('');
            const confirming = ref(false);
            const presetText = ref(null);
            const presetValues = ref({});
            const busy = ref(false);
            let timer = null;
            const presetField = props.bench.fields.find(f => f.type === 'preset');
            // the bench's own field for each model preset value (jllm-eval: the target's)
            const MODEL_KEYS = { provider: ['provider', 'TARGET_PROVIDER'], model: ['model', 'TARGET_MODEL'], baseUrl: ['baseUrl', 'TARGET_BASE'],
                thinking: ['thinking', 'TARGET_THINKING'], context: ['context', 'TARGET_CTX_TOKENS'] };
            const fieldKeys = props.bench.fields.map(f => f.key);
            const modelTargets = {};
            Object.keys(MODEL_KEYS).forEach(k => {
                const key = MODEL_KEYS[k].find(c => fieldKeys.includes(c));
                if (key) modelTargets[k] = key;
            });
            const resumeFieldKey = props.bench.runs ? props.bench.runs.resumeField : null;
                        const modelPresets = ref({});
            const modelPick = ref('');
            const fileNames = ref([]);
            api('GET', '/api/models').then(r => {
                const m = r.presets;
                modelPresets.value = m;
                fileNames.value = r.files;
                if (store.activePreset && m[store.activePreset]) applyModel(store.activePreset);
            }).catch(() => {});
            // fields of the same meaning in other benches (a preset saved on one bench fills another)
            const ALIASES = Object.keys(MODEL_KEYS).map(k => MODEL_KEYS[k]);
            function applyModel(name) {
                modelPick.value = name;
                const preset = modelPresets.value[name];
                if (!preset) return;
                const has = v => v !== undefined && v !== null && String(v).trim() !== '';
                fieldKeys.forEach(key => {
                    if (has(preset[key])) { values[key] = String(preset[key]); return; }
                    const group = ALIASES.find(g => g.includes(key));
                    const from = group && group.find(a => has(preset[a]));
                    if (from) values[key] = String(preset[from]);
                });
            }
            const saveName = ref('');
            const saveMessage = ref('');
            async function savePreset() {
                const name = (saveName.value || store.activePreset).trim();
                saveMessage.value = '';
                if (!name) { saveMessage.value = 'Give the preset a name.'; return; }
                const entry = {};
                fieldKeys.forEach(k => { if (k !== resumeFieldKey && values[k] !== undefined) entry[k] = String(values[k]); });
                try {
                    const saved = {};
                    Object.keys(modelPresets.value).filter(n => !fileNames.value.includes(n)).forEach(n => { saved[n] = modelPresets.value[n]; });
                    const r = await api('PUT', '/api/models', Object.assign(saved, { [name]: entry }));
                    modelPresets.value = r.presets;
                    fileNames.value = r.files;
                    modelPick.value = name;
                    saveMessage.value = 'Saved "' + name + '" with ' + Object.keys(entry).length + ' values.';
                } catch (e) {
                    saveMessage.value = e.message;
                }
            }

            async function loadPresetValues() {
                const name = presetField ? values[presetField.key] : '';
                if (!name || name === 'none') { presetValues.value = {}; return; }
                try {
                    const r = await api('GET', '/api/benches/' + props.bench.id + '/preset?field=' + encodeURIComponent(presetField.key)
                        + '&name=' + encodeURIComponent(name));
                    const parsed = {};
                    r.text.split(/\r?\n/).forEach(line => {
                        const m = line.match(/^\s*([A-Za-z_][A-Za-z0-9_]*)=(.*)$/);
                        if (m && !/^\s*#/.test(line)) parsed[m[1]] = m[2].replace(/^"(.*)"$|^'(.*)'$/, '$1$2');
                    });
                    presetValues.value = parsed;
                } catch (e) {
                    presetValues.value = {};
                }
            }
            if (presetField) watch(() => values[presetField.key], loadPresetValues);

            async function loadRuns() {
                if (!props.bench.runs) return;
                try {
                    runs.value = await api('GET', '/api/benches/' + props.bench.id + '/runs');
                } catch (e) {
                    previewError.value = e.message;
                }
            }

            async function refresh() {
                try {
                    preview.value = await api('POST', '/api/benches/' + props.bench.id + '/command', values);
                    previewError.value = '';
                    props.bench.values = Object.assign({}, values);
                } catch (e) {
                    preview.value = null;
                    previewError.value = e.message;
                }
            }

            watch(values, () => {
                clearTimeout(timer);
                timer = setTimeout(refresh, 350);
            });
            const reportRuns = ref(null);
            const reportError = ref('');
            async function loadReportRuns() {
                reportError.value = '';
                reportRuns.value = null;
                try { reportRuns.value = await api('GET', '/api/reports/runs'); } catch (e) { reportError.value = e.message; }
            }
            function pick(run, action) {
                Object.assign(values, { action: action, bench: run.bench, stamp: run.stamp });
            }
            function compared() {
                return (values.runs || '').split(/[\s,]+/).filter(x => x);
            }
            function compare(run, on) {
                const rest = compared().filter(x => x !== run.stamp);
                Object.assign(values, { action: 'compare', runs: (on ? rest.concat(run.stamp) : rest).join(' ') });
            }

            const saver = () => {
                if (!(saveName.value || store.activePreset).trim()) {
                    const n = window.prompt('Save the current values as a preset named:', store.activePreset || '');
                    if (!n || !n.trim()) return;
                    saveName.value = n.trim();
                }
                savePreset();
            };
            onMounted(() => {
                store.saver = saver;
                loadRuns(); refresh(); loadPresetValues();
                if (props.bench.id === 'reports') loadReportRuns();
            });
            onBeforeUnmount(() => { clearTimeout(timer); if (store.saver === saver) store.saver = null; });

            async function start() {
                busy.value = true;
                startError.value = '';
                try {
                    const job = await api('POST', '/api/benches/' + props.bench.id + '/start', values);
                    confirming.value = false;
                    store.job = job;
                    go('job', { job: job.id });
                } catch (e) {
                    startError.value = e.message;
                } finally {
                    busy.value = false;
                }
            }

            async function showPreset(name) {
                const field = props.bench.fields.find(f => f.type === 'preset');
                try {
                    const r = await api('GET', '/api/benches/' + props.bench.id + '/preset?field=' + encodeURIComponent(field.key)
                        + '&name=' + encodeURIComponent(name));
                    presetText.value = { name: name, text: r.text };
                } catch (e) {
                    previewError.value = e.message;
                }
            }

            function reset() {
                const defaults = {};
                props.bench.fields.forEach(f => { defaults[f.key] = f.default || (f.type === 'bool' ? 'false' : ''); });
                Object.assign(values, defaults);
            }

            return () => {
                const b = props.bench;
                const resumeKey = b.runs ? b.runs.resumeField : null;
                const resuming = resumeKey && values[resumeKey];
                const sections = [];
                const bySection = {};
                b.fields.forEach(f => {
                    const s = f.section || 'Options';
                    if (!bySection[s]) { bySection[s] = { basic: [], advanced: [] }; sections.push(s); }
                    bySection[s][f.advanced ? 'advanced' : 'basic'].push(f);
                });
                const input = f => h(FieldInput, {
                    key: f.key, field: f, values: values, presets: (b.presets || {})[f.key], runs: runs.value,
                    presetValues: presetValues.value,
                    onPreset: showPreset
                });
                const running = store.job && store.job.state === 'RUNNING';
                const keys = preview.value ? preview.value.keys : {};
                const unsetKeys = Object.keys(keys || {}).filter(k => keys[k] === 'unset');
                return h('div', [
                    h('h2', b.combo || b.title),
                    b.combo ? card(null, [h('label', { class: 'field' }, [
                        h('span', 'Agent'),
                        h('select', { value: b.id, onChange: e => go('bench:' + e.target.value) },
                            store.state.benches.filter(o => o.combo === b.combo).map(o => h('option', { value: o.id }, o.agent)))
                    ])]) : null,
                    h('p', { class: 'hint' }, [b.summary, ' ', b.docs ? h('a', { href: '#', onClick: e => { e.preventDefault(); openFile(b.docs); } }, 'README') : null]),
                    resuming && b.runs.resumeOnly
                        ? notice('warn', 'Resume: only the run is passed; the runner keeps the original parameters. Set the same environment (keys, DOCKER_HOST) as the original run.')
                        : null,
                    card('Presets', [
                        h('p', { class: 'hint' }, [store.activePreset ? 'Active preset: ' + store.activePreset + '. ' : 'No active preset. ',
                            'Choose it on the ', h('a', { href: '#', onClick: e => { e.preventDefault(); go('env'); } }, 'Environment'), ' page.']),
                        h('div', { class: 'row' }, [
                            h('input', { placeholder: 'preset name, e.g. qwen-126', value: saveName.value || store.activePreset, list: 'presetNames',
                                onInput: ev => { saveName.value = ev.target.value; }, style: 'flex:1' }),
                            h('datalist', { id: 'presetNames' }, Object.keys(modelPresets.value).sort().map(n => h('option', { value: n }))),
                            h('button', { class: 'btn primary', type: 'button', onClick: savePreset }, 'Save current values as preset')
                        ]),
                        h('p', { class: 'hint' }, saveMessage.value || 'A preset keeps every value of this form (not keys). Saving under an existing name replaces it.')
                    ]),
                    sections.map(s => card(s, [
                        bySection[s].basic.length ? h('div', { class: 'grid' }, bySection[s].basic.map(input)) : null,
                        bySection[s].advanced.length ? h('details', [
                            h('summary', 'More ' + s.toLowerCase() + ' options'),
                            h('div', { class: 'grid' }, bySection[s].advanced.map(input))
                        ]) : null,
                        s === 'Resume' ? h('div', { class: 'row', style: 'margin-top:8px' }, [
                            h('button', { class: 'btn', type: 'button', onClick: loadRuns }, 'Reload runs'),
                            values[resumeKey] ? h('button', { class: 'btn', type: 'button', onClick: () => openDir(runs.value.find(r => r.name === values[resumeKey]).dir) }, 'Open run folder') : null
                        ]) : null
                    ])),
                    b.id === 'reports' ? card('Runs', [
                        notice('error', reportError.value),
                        reportRuns.value === null && !reportError.value ? h('p', { class: 'hint' }, 'Reading the results…') : null,
                        reportRuns.value ? h('table', { class: 'list' }, [
                            h('thead', h('tr', ['Compare', 'Bench', 'Run', 'Levels', 'Batches', 'Scored', 'Final', 'Recorded', ''].map(t => h('th', t)))),
                            h('tbody', reportRuns.value.map(r => h('tr', [
                                h('td', r.bench === 'harness-bench' ? h('input', {
                                    type: 'checkbox', checked: compared().includes(r.stamp),
                                    onChange: e => compare(r, e.target.checked)
                                }) : null),
                                h('td', r.bench), h('td', r.stamp), h('td', r.levels || ''),
                                h('td', r.batched ? String(r.batches) + (r.planned ? ' / ' + r.planned : '') : 'single'),
                                h('td', String(r.scored)),
                                h('td', h('span', { class: 'badge ' + (r.final ? 'ok' : '') }, r.final ? 'final' : r.complete ? 'complete' : 'partial')),
                                h('td', h('span', { class: 'badge ' + (r.recorded ? 'ok' : '') }, r.recorded ? 'yes' : 'no')),
                                h('td', { class: 'row' }, [
                                    r.batched ? h('button', { class: 'btn', type: 'button', onClick: () => pick(r, 'total') }, 'Total') : null,
                                    r.final && !r.recorded ? h('button', { class: 'btn', type: 'button', onClick: () => pick(r, 'record') }, 'Record') : null
                                ])
                            ])))
                        ]) : null,
                        h('div', { class: 'row', style: 'margin-top:8px' }, [
                            h('button', { class: 'btn', type: 'button', onClick: loadReportRuns }, 'Reload runs'),
                            h('span', { class: 'hint' }, 'A button fills the form; Start runs it. jllm-eval reports: action jllm-eval.')
                        ])
                    ]) : null,
                    card('Command', [
                        b.keys.length ? h('div', { class: 'row', style: 'margin-bottom:6px' }, b.keys.map(k => h('span', {
                            class: 'badge ' + (keys && keys[k] && keys[k] !== 'unset' ? 'ok' : ''),
                            title: keys && keys[k] === 'inherited' ? 'from the shell the runner was started in' : ''
                        }, k + (keys && keys[k] && keys[k] !== 'unset' ? ' set' : ' not set')))) : null,
                        unsetKeys.length === b.keys.length && b.keys.length
                            ? h('div', { class: 'hint' }, ['No key set: fine for fake runs and local endpoints; otherwise set one in ',
                                h('a', { href: '#', onClick: e => { e.preventDefault(); go('env'); } }, 'Environment'), '.'])
                            : null,
                        previewError.value ? notice('error', previewError.value) : null,
                        preview.value ? h('pre', { class: 'cmd' }, preview.value.display) : null,
                        h('div', { class: 'row' }, [
                            h('button', {
                                class: 'btn primary', type: 'button',
                                disabled: !preview.value || running,
                                onClick: () => { startError.value = ''; confirming.value = true; }
                            }, resuming ? 'Resume…' : 'Start…'),
                            h('button', { class: 'btn', type: 'button', onClick: reset }, 'Reset to defaults'),
                            running ? h('span', { class: 'hint' }, 'A job is running: one evaluation at a time.') : null
                        ])
                    ]),
                    confirming.value ? h('div', { class: 'dialog-back', onClick: e => { if (e.target === e.currentTarget) confirming.value = false; } }, [
                        h('div', { class: 'dialog' }, [
                            h('h3', (resuming ? 'Resume ' : 'Start ') + b.title + '?'),
                            h('p', { class: 'hint' }, 'A run with a real model costs money and quota; nothing else may run against the same model or Docker host meanwhile.'),
                            h('pre', { class: 'cmd' }, preview.value ? preview.value.display : ''),
                            startError.value ? notice('error', startError.value) : null,
                            h('div', { class: 'row' }, [
                                h('button', { class: 'btn primary', type: 'button', disabled: busy.value, onClick: start }, busy.value ? 'Checking…' : 'Run'),
                                h('button', { class: 'btn', type: 'button', onClick: () => { confirming.value = false; } }, 'Cancel')
                            ])
                        ])
                    ]) : null,
                    presetText.value ? h('div', { class: 'dialog-back', onClick: e => { if (e.target === e.currentTarget) presetText.value = null; } }, [
                        h('div', { class: 'dialog' }, [
                            h('h3', presetText.value.name),
                            h('pre', { class: 'cmd' }, presetText.value.text),
                            h('button', { class: 'btn', type: 'button', onClick: () => { presetText.value = null; } }, 'Close')
                        ])
                    ]) : null
                ]);
            };
        }
    });

    // ---- job log

    const JobPage = defineComponent({
        props: { jobId: String },
        setup(props) {
            const info = ref(null);
            const text = ref('');
            const error = ref('');
            const pre = ref(null);
            let offset = 0;
            let timer = null;
            let stopped = false;
            const MAX = 2 * 1024 * 1024;

            async function loadInfo() {
                const list = await api('GET', '/api/jobs');
                info.value = list.find(j => j.id === props.jobId) || null;
            }

            async function poll() {
                if (stopped) return;
                try {
                    let done = false;
                    for (let i = 0; i < 20; i++) {
                        const chunk = await api('GET', '/api/jobs/log?id=' + encodeURIComponent(props.jobId) + '&from=' + offset);
                        const atBottom = pre.value && pre.value.scrollTop + pre.value.clientHeight >= pre.value.scrollHeight - 30;
                        if (chunk.text) {
                            let t = text.value + chunk.text.replace(ANSI, '');
                            if (t.length > MAX) t = '[… earlier output cut, full log in the log file …]\n' + t.slice(t.length - MAX);
                            text.value = t;
                            if (atBottom !== false) nextTick(() => { if (pre.value) pre.value.scrollTop = pre.value.scrollHeight; });
                        }
                        offset = chunk.next;
                        done = chunk.done;
                        if (chunk.next - chunk.offset < 256 * 1024) break;
                    }
                    if (done) {
                        await loadInfo();
                        return;
                    }
                    if (!info.value || info.value.state !== 'RUNNING') await loadInfo();
                } catch (e) {
                    error.value = e.message;
                }
                timer = setTimeout(poll, 1500);
            }

            onMounted(async () => {
                try { await loadInfo(); } catch (e) { error.value = e.message; }
                poll();
            });
            onBeforeUnmount(() => { stopped = true; clearTimeout(timer); });

            async function stop() {
                if (!confirm('Stop the job? Processes it started are killed; Docker containers it started may stay (docker ps).')) return;
                try {
                    info.value = await api('POST', '/api/job/stop');
                    store.job = info.value;
                } catch (e) {
                    error.value = e.message;
                }
            }

            const tick = ref(0);
            const clock = setInterval(() => { tick.value++; }, 1000);
            onBeforeUnmount(() => clearInterval(clock));

            return () => {
                tick.value;
                const j = info.value;
                return h('div', [
                    h('h2', j ? j.title : 'Job'),
                    j ? h('div', { class: 'row' }, [
                        badge(j.state),
                        h('span', { class: 'hint' }, 'started ' + fmtTime(j.startedAt) + ' · ' + elapsed(j.startedAt, j.endedAt)),
                        j.exitCode !== null && j.exitCode !== undefined
                            ? h('span', { class: 'hint' }, 'exit ' + j.exitCode + (EXIT_CODES[j.exitCode] ? ': ' + EXIT_CODES[j.exitCode] : ''))
                            : null,
                        j.state === 'RUNNING' ? h('button', { class: 'btn danger', type: 'button', onClick: stop }, 'Stop') : null,
                        h('button', { class: 'btn', type: 'button', onClick: () => openFile(store.state.logDir + '/' + j.log) }, 'Log file')
                    ]) : null,
                    j ? h('pre', { class: 'cmd' }, j.display) : null,
                    notice('error', error.value),
                    h('pre', { class: 'log', ref: pre }, text.value)
                ]);
            };
        }
    });

    const HistoryPage = defineComponent({
        setup() {
            const jobs = ref([]);
            const error = ref('');
            onMounted(async () => {
                try { jobs.value = await api('GET', '/api/jobs'); } catch (e) { error.value = e.message; }
            });
            return () => h('div', [
                h('h2', 'Jobs'),
                notice('error', error.value),
                card(null, [jobs.value.length ? h('table', { class: 'list' }, [
                    h('thead', h('tr', ['Started', 'Job', 'State', 'Exit', 'Duration'].map(t => h('th', t)))),
                    h('tbody', jobs.value.map(j => h('tr', { class: 'click', onClick: () => go('job', { job: j.id }) }, [
                        h('td', fmtTime(j.startedAt)),
                        h('td', j.title),
                        h('td', badge(j.state)),
                        h('td', j.exitCode === null || j.exitCode === undefined ? '' : String(j.exitCode)),
                        h('td', elapsed(j.startedAt, j.endedAt))
                    ])))
                ]) : h('p', { class: 'hint' }, 'No jobs yet.')])
            ]);
        }
    });

    // ---- recorded runs (the store eval/data)

    const RunsPage = defineComponent({
        setup() {
            const data = ref(null);
            const evalName = ref('harness-bench');
            const error = ref('');
            const message = ref('');
            const busy = ref(false);
            const noteEdit = ref(null);      // { eval, run, text, preview }
            const deletePlan = ref(null);    // the plan of GET /delete

            async function load() {
                error.value = '';
                try {
                    data.value = await api('GET', '/api/store');
                    const withRuns = data.value.evals.find(e => e.runs.length);
                    if (!data.value.evals.find(e => e.eval === evalName.value && e.runs.length) && withRuns) evalName.value = withRuns.eval;
                } catch (e) {
                    error.value = e.message;
                }
            }
            onMounted(load);

            async function act(method, path, body, done) {
                busy.value = true;
                error.value = '';
                message.value = '';
                try {
                    const r = await api(method, '/api/store/' + encodeURIComponent(evalName.value) + path, body);
                    if (r && r.evals) data.value = r; else await load();
                    if (done) done(r);
                } catch (e) {
                    error.value = e.message;
                } finally {
                    busy.value = false;
                }
            }

            const runPath = run => '/' + encodeURIComponent(run.id);

            function setDetail(run, on) {
                act('POST', runPath(run) + '/detail', { on: on ? 'true' : 'false' });
            }

            function rebuild(run) {
                act('POST', runPath(run) + '/rebuild', {}, () => { message.value = run.id + ': rebuilt from its raw output.'; });
            }

            function rebuildAll() {
                act('POST', '/rebuild', {}, r => {
                    message.value = 'Rebuilt: ' + (r.rebuilt.length ? r.rebuilt.join(', ') : 'none')
                        + '. Averages only, from the stored task lines (no raw output here): '
                        + (r.averaged.length ? r.averaged.join(', ') : 'none')
                        + '. Skipped (no raw output, no task lines): ' + (r.skipped.length ? r.skipped.join(', ') : 'none') + '.';
                });
            }

            async function askDelete(run) {
                error.value = '';
                try {
                    deletePlan.value = await api('GET', '/api/store/' + encodeURIComponent(evalName.value) + runPath(run) + '/delete');
                } catch (e) {
                    error.value = e.message;
                }
            }

            function confirmDelete() {
                const run = deletePlan.value.run;
                act('POST', runPath(run) + '/delete', {}, () => {
                    message.value = run.id + ' deleted.';
                    deletePlan.value = null;
                });
            }

            function saveNote() {
                const n = noteEdit.value;
                act('POST', runPath(n.run) + '/note', { text: n.text }, () => { noteEdit.value = null; });
            }

            return () => {
                const d = data.value;
                const running = d && d.running;
                const current = d ? d.evals.find(e => e.eval === evalName.value) : null;
                const runs = current ? current.runs : [];
                // a cost of 0 with tokens used means the run had no price, not a free run
                const fmtCost = (v, tokens) => v === undefined || v === null || (v === 0 && tokens > 0) ? '-' : v.toFixed(2);
                const fmtTok = v => v === undefined || v === null ? '-' : v >= 1e6 ? (v / 1e6).toFixed(1) + 'M' : v >= 1e3 ? (v / 1e3).toFixed(1) + 'k' : String(v);
                const link = (text, path) => h('a', { href: '#', onClick: e => { e.preventDefault(); openFile(path); } }, text);
                return h('div', [
                    h('h2', 'Runs'),
                    h('p', { class: 'hint' }, 'The recorded runs: eval/data/<eval>.jsonl and the half-year detail files (tracked). '
                        + 'Detail publishes the run\'s task table as eval/data/<eval>/runs/<id>.md; a note is published as notes/<n>.md. '
                        + 'Raw output (eval/results, git-ignored) is needed only to rebuild a run.'),
                    running ? notice('warn', 'A job is running: the runs can be changed when it ends.') : null,
                    notice('error', error.value),
                    message.value ? notice('ok', message.value) : null,
                    d ? h('div', { class: 'row', style: 'margin:8px 0' }, d.evals.map(e => h('button', {
                        class: 'btn' + (e.eval === evalName.value ? ' primary' : ''), type: 'button',
                        onClick: () => { evalName.value = e.eval; message.value = ''; }
                    }, e.eval + ' (' + e.runs.length + ')'))) : h('p', { class: 'hint' }, 'Reading the store…'),
                    current ? card(null, [
                        h('div', { class: 'row', style: 'margin-bottom:8px' }, [
                            link('Runs page', current.index), link('Failure rate per task', current.tasks), link('All evals', 'eval/index.md'),
                            h('button', { class: 'btn', type: 'button', disabled: busy.value || running || !runs.length, onClick: rebuildAll,
                                title: 'Rebuild every run whose raw output is on this machine' }, 'Rebuild all'),
                            h('button', { class: 'btn', type: 'button', onClick: load }, 'Reload')
                        ]),
                        runs.length ? h('table', { class: 'list' }, [
                            h('thead', h('tr', ['Date', 'Run', 'Harness'].concat(evalName.value === 'harness-bench' ? ['Levels'] : [],
                                ['Model', 'Status', 'Passed', 'Cost USD', 'Tokens', 'Detail', 'Note', '']).map(t => h('th', t)))),
                            h('tbody', runs.map(r => h('tr', [
                                h('td', r.date.slice(0, 10)),
                                h('td', r.page ? link(r.id, r.page) : r.id),
                                h('td', r.harness),
                                evalName.value === 'harness-bench' ? h('td', r.levels) : null,
                                h('td', r.model),
                                h('td', h('span', { class: 'badge ' + (r.status === 'final' ? 'ok' : '') }, r.status)),
                                h('td', r.passed + '/' + r.tasks + (r.tasks ? ' (' + (100 * r.passed / r.tasks).toFixed(1) + '%)' : '')),
                                h('td', fmtCost(r.costUsd, r.tokens)),
                                h('td', fmtTok(r.tokens)),
                                h('td', h('input', {
                                    type: 'checkbox', checked: r.detail, disabled: busy.value || running,
                                    title: 'Publish the task table of this run as a page', onChange: e => setDetail(r, e.target.checked)
                                })),
                                h('td', h('button', {
                                    class: 'btn', type: 'button', disabled: busy.value || running,
                                    onClick: () => { noteEdit.value = { run: r, text: r.note ? r.note.text : '', preview: false }; }
                                }, r.note ? '#' + r.note.n : 'Add')),
                                h('td', { class: 'row' }, [
                                    h('button', {
                                        class: 'btn', type: 'button', disabled: busy.value || running || !r.rawPresent,
                                        title: r.rawPresent ? 'Read the raw output again and replace the run' : 'The raw output of this run is not on this machine',
                                        onClick: () => rebuild(r)
                                    }, 'Rebuild'),
                                    h('button', { class: 'btn danger', type: 'button', disabled: busy.value || running, onClick: () => askDelete(r) }, 'Delete…')
                                ])
                            ])))
                        ]) : h('p', { class: 'hint' }, 'No recorded run of ' + current.eval + '.')
                    ]) : null,
                    noteEdit.value ? h('div', { class: 'dialog-back' }, [
                        h('div', { class: 'dialog' }, [
                            h('h3', 'Note of ' + evalName.value + ' run ' + noteEdit.value.run.id
                                + (noteEdit.value.run.note ? ' (#' + noteEdit.value.run.note.n + ')' : '')),
                            h('p', { class: 'hint' }, 'Markdown. Published as eval/data/' + evalName.value + '/notes/<n>.md and linked from the run\'s row. '
                                + 'Saving an empty note removes it; its number is not given out again.'),
                            h('div', { class: 'row', style: 'margin-bottom:6px' }, [
                                h('button', { class: 'btn' + (noteEdit.value.preview ? '' : ' primary'), type: 'button', onClick: () => { noteEdit.value.preview = false; } }, 'Edit'),
                                h('button', { class: 'btn' + (noteEdit.value.preview ? ' primary' : ''), type: 'button', onClick: () => { noteEdit.value.preview = true; } }, 'Preview')
                            ]),
                            noteEdit.value.preview
                                ? h('div', { class: 'md', style: 'min-height:240px', innerHTML: MD.render(noteEdit.value.text, '') })
                                : h('textarea', {
                                    value: noteEdit.value.text, rows: 14, style: 'width:100%;font-family:monospace',
                                    onInput: e => { noteEdit.value.text = e.target.value; }
                                }),
                            notice('error', error.value),
                            h('div', { class: 'row', style: 'margin-top:8px' }, [
                                h('button', { class: 'btn primary', type: 'button', disabled: busy.value, onClick: saveNote }, 'Save'),
                                h('button', { class: 'btn', type: 'button', onClick: () => { noteEdit.value = null; } }, 'Cancel')
                            ])
                        ])
                    ]) : null,
                    deletePlan.value ? h('div', { class: 'dialog-back' }, [
                        h('div', { class: 'dialog' }, [
                            h('h3', 'Delete ' + deletePlan.value.eval + ' run ' + deletePlan.value.run.id + '?'),
                            h('p', [
                                deletePlan.value.run.date.slice(0, 10) + ', ' + deletePlan.value.run.harness + ', ' + deletePlan.value.run.model + ', '
                                + deletePlan.value.run.status + ', ' + deletePlan.value.run.totals.passed + '/' + deletePlan.value.run.totals.tasks + '.'
                            ]),
                            h('p', 'Everything of this run is deleted and cannot be restored (only git history keeps the tracked lines):'),
                            h('ul', [
                                h('li', 'its line in eval/data/' + deletePlan.value.eval + '.jsonl'),
                                h('li', deletePlan.value.taskLines + ' task line(s) in the detail file of its half-year')
                            ].concat(deletePlan.value.files.map(f => h('li', h('code', f))))),
                            deletePlan.value.files.some(f => f.startsWith('eval/results/') && !f.startsWith('eval/results/_runner/')) || deletePlan.value.files.some(f => f.startsWith('eval/jllm-eval/'))
                                ? null : h('p', { class: 'hint' }, 'No raw output of this run is on this machine.'),
                            notice('error', error.value),
                            h('div', { class: 'row' }, [
                                h('button', { class: 'btn danger', type: 'button', disabled: busy.value, onClick: confirmDelete }, busy.value ? 'Deleting…' : 'Delete'),
                                h('button', { class: 'btn', type: 'button', onClick: () => { deletePlan.value = null; } }, 'Cancel')
                            ])
                        ])
                    ]) : null
                ]);
            };
        }
    });

    // ---- results

    const results = reactive({ path: null, text: '', kind: '', dir: 'eval/results', entries: [], error: '' });

    async function openFile(path) {
        go('results');
        results.error = '';
        try {
            const r = await api('GET', '/api/files?path=' + encodeURIComponent(path));
            results.path = path;
            results.text = r.text;
            results.kind = path.endsWith('.md') ? 'md' : 'text';
            const dir = path.includes('/') ? path.slice(0, path.lastIndexOf('/')) : '';
            if (dir && dir !== results.dir) await openDir(dir, true);
        } catch (e) {
            results.error = e.message;
        }
    }

    async function openDir(path, keepFile) {
        go('results');
        results.error = '';
        try {
            results.entries = await api('GET', '/api/dir?path=' + encodeURIComponent(path));
            results.dir = path;
            if (!keepFile) {
                const summary = results.entries.find(e => e.name === 'summary.md' || e.name === 'total.md');
                if (summary) await openFile(summary.path);
            }
        } catch (e) {
            results.error = e.message;
        }
    }

    const ResultsPage = defineComponent({
        setup() {
            onMounted(() => {
                if (!results.entries.length) openDir(results.dir, true);
                if (!results.path && store.state.indexes.length) openFile(store.state.indexes[0]);
            });
            function clickMd(e) {
                const a = e.target.closest('a[data-path]');
                if (a) {
                    e.preventDefault();
                    const p = a.getAttribute('data-path');
                    if (/\.(md|log|json|jsonl|txt|env)$/i.test(p)) openFile(p); else openDir(p);
                }
            }
            return () => {
                const parts = results.dir.split('/');
                return h('div', [
                    h('h2', 'Results'),
                    h('div', { class: 'row', style: 'margin:8px 0' }, store.state.indexes.map(p =>
                        h('button', { class: 'btn', type: 'button', onClick: () => openFile(p) }, p))),
                    notice('error', results.error),
                    h('div', { class: 'split' }, [
                        card(null, [
                            h('div', { class: 'crumbs' }, parts.map((p, i) => [
                                i ? ' / ' : '',
                                h('a', { onClick: () => openDir(parts.slice(0, i + 1).join('/'), true) }, p)
                            ])),
                            h('div', { class: 'files' }, h('table', { class: 'list' }, h('tbody', results.entries.map(e =>
                                h('tr', { class: 'click', onClick: () => e.directory ? openDir(e.path) : openFile(e.path) }, [
                                    h('td', (e.directory ? '📁 ' : '') + e.name),
                                    h('td', { class: 'hint' }, e.directory ? '' : (e.size > 1024 ? Math.round(e.size / 1024) + ' KB' : e.size + ' B'))
                                ])))))
                        ]),
                        card(results.path || null, [
                            results.kind === 'md'
                                ? h('div', { class: 'md', innerHTML: MD.render(results.text, results.path), onClick: clickMd })
                                : h('pre', { class: 'log', style: 'height:auto;max-height:75vh' }, results.text.replace(ANSI, ''))
                        ])
                    ])
                ]);
            };
        }
    });

    // ---- environment

    const EnvPage = defineComponent({
        setup() {
            const env = ref(null);
            const edits = reactive({});
            const custom = reactive({ name: '', value: '' });
            const message = ref('');
            const error = ref('');
            const models = ref({});
            const fileNames = ref([]);
            const newModel = reactive({ name: '', provider: 'llamacpp', model: '', baseUrl: '', thinking: '', context: '' });
            const MODEL_COLS = [['provider', 'Provider'], ['model', 'Model'], ['baseUrl', 'Base URL (no /v1)'], ['thinking', 'Thinking'], ['context', 'Context']];

            async function saveModels(next) {
                error.value = '';
                message.value = '';
                try {
                    const r = await api('PUT', '/api/models', next);
                    models.value = r.presets;
                    fileNames.value = r.files;
                    message.value = 'Saved.';
                } catch (e) {
                    error.value = e.message;
                }
            }
            function savedModels() {
                const saved = {};
                Object.keys(models.value).filter(n => !fileNames.value.includes(n)).forEach(n => { saved[n] = models.value[n]; });
                return saved;
            }
            function addModel() {
                const name = newModel.name.trim();
                if (!name) { error.value = 'Give the model preset a name.'; return; }
                const entry = {};
                MODEL_COLS.forEach(c => { entry[c[0]] = newModel[c[0]]; });
                saveModels(Object.assign(savedModels(), { [name]: entry }));
                newModel.name = '';
            }
            async function chooseActive(name) {
                error.value = '';
                try {
                    store.activePreset = (await api('PUT', '/api/active-preset', { name: name })).name;
                    message.value = store.activePreset ? 'Active preset: ' + store.activePreset + '.' : 'No active preset.';
                } catch (e) {
                    error.value = e.message;
                }
            }
            function removeModel(name) {
                const next = savedModels();
                delete next[name];
                if (store.activePreset === name) store.activePreset = '';
                saveModels(next);
            }

            async function load() {
                api('GET', '/api/models').then(r => { models.value = r.presets; fileNames.value = r.files; }).catch(() => {});
                api('GET', '/api/active-preset').then(r => { store.activePreset = r.name; }).catch(() => {});
                env.value = await api('GET', '/api/env');
                Object.keys(edits).forEach(k => delete edits[k]);
            }
            onMounted(() => { store.saver = saveAll; load().catch(e => { error.value = e.message; }); });
            onBeforeUnmount(() => { if (store.saver === saveAll) store.saver = null; });

            async function save(changes) {
                error.value = '';
                message.value = '';
                try {
                    env.value = await api('PUT', '/api/env', changes);
                    Object.keys(edits).forEach(k => delete edits[k]);
                    message.value = 'Saved.';
                } catch (e) {
                    error.value = e.message;
                }
            }

            function saveAll() {
                const changes = {};
                Object.keys(edits).forEach(k => {
                    if (edits[k] !== undefined && !(isSecret(k) && edits[k] === '')) changes[k] = edits[k];
                });
                if (custom.name.trim()) changes[custom.name.trim()] = custom.value;
                custom.name = '';
                custom.value = '';
                save(changes);
            }

            function isSecret(name) {
                return env.value.knownSecrets.includes(name) || /KEY|TOKEN|SECRET|PASSWORD|PASSWD|CREDENTIAL/i.test(name);
            }

            return () => {
                const e = env.value;
                if (!e) return h('div', [h('h2', 'Environment'), notice('error', error.value)]);
                const plainNames = Array.from(new Set(e.knownPlain.concat(Object.keys(e.plain)))).sort();
                const secretNames = Array.from(new Set(e.knownSecrets.concat(e.secretsSet))).sort();
                return h('div', [
                    h('h2', 'Environment'),
                    h('p', { class: 'hint' }, 'Variables given to every job, on top of the environment the runner was started from. '
                        + 'Plain values are saved in ' + store.state.settingsFile + '; keys stay in the runner\'s memory only and are never shown again.'),
                    card('Presets (saved)', [
                        h('p', { class: 'hint' }, 'Saved from the "Presets" card of any bench page: every value of that run configuration. The .env files of eval/presets are listed too (file: copy them by saving under the same name). The active preset is chosen here and fills the fields of every bench page when it opens.'),
                        h('label', { class: 'field' }, [
                            h('span', 'Active preset (every bench page starts from it)'),
                            h('select', { value: store.activePreset, onChange: e => chooseActive(e.target.value) },
                                [h('option', { value: '' }, 'none')].concat(Object.keys(models.value).sort().map(n => h('option', { value: n }, n))))
                        ]),
                        Object.keys(models.value).length ? h('table', { class: 'list' }, [
                            h('thead', h('tr', [h('th', 'Name')].concat(MODEL_COLS.map(c => h('th', c[1]))).concat([h('th', 'Saved'), h('th')]))),
                            h('tbody', Object.keys(models.value).sort().map(n => h('tr', [h('td', h('code', n))]
                                .concat(MODEL_COLS.map(c => h('td', models.value[n][c[0]] || models.value[n][({ provider: 'TARGET_PROVIDER', model: 'TARGET_MODEL', baseUrl: 'TARGET_BASE', thinking: 'TARGET_THINKING', context: 'TARGET_CTX_TOKENS' })[c[0]]] || '')).concat([h('td', Object.keys(models.value[n]).length + ' values')]))
                                .concat([h('td', fileNames.value.includes(n) ? h('span', { class: 'hint' }, 'file') : h('button', { class: 'btn', type: 'button', onClick: () => removeModel(n) }, 'Delete'))]))))
                        ]) : h('p', { class: 'hint' }, 'None yet.'),
                        h('div', { class: 'row' }, [h('input', { placeholder: 'name, e.g. qwen-126', value: newModel.name, onInput: ev => { newModel.name = ev.target.value; } })]
                            .concat(MODEL_COLS.map(c => h('input', { placeholder: c[1], value: newModel[c[0]], style: c[0] === 'baseUrl' ? 'flex:1' : '',
                                onInput: ev => { newModel[c[0]] = ev.target.value; } })))
                            .concat([h('button', { class: 'btn', type: 'button', onClick: addModel }, 'Add / replace')]))
                    ]),
                    card('Keys (memory only)', [h('table', { class: 'list' }, h('tbody', secretNames.map(n => h('tr', [
                        h('td', { style: 'width:240px' }, h('code', n)),
                        h('td', { style: 'width:200px' }, e.secretsSet.includes(n)
                            ? h('span', { class: 'badge ok' }, 'set in runner')
                            : e.inherited[n] ? h('span', { class: 'badge ok' }, 'inherited') : h('span', { class: 'hint' }, 'not set')),
                        h('td', h('input', {
                            type: 'password', autocomplete: 'off', placeholder: e.secretsSet.includes(n) ? 'replace…' : 'value',
                            value: edits[n] || '', onInput: ev => { edits[n] = ev.target.value; }, style: 'width:100%'
                        })),
                        h('td', { style: 'width:80px' }, e.secretsSet.includes(n)
                            ? h('button', { class: 'btn', type: 'button', onClick: () => save({ [n]: '' }) }, 'Clear') : null)
                    ]))))]),
                    card('Settings (saved)', [h('table', { class: 'list' }, h('tbody', plainNames.map(n => h('tr', [
                        h('td', { style: 'width:240px' }, h('code', n)),
                        h('td', { style: 'width:200px' }, e.plain[n] !== undefined ? h('span', { class: 'badge ok' }, 'set')
                            : e.inherited[n] ? h('span', { class: 'badge ok' }, 'inherited') : h('span', { class: 'hint' }, 'not set')),
                        h('td', h('input', {
                            type: 'text', value: edits[n] !== undefined ? edits[n] : (e.plain[n] || ''),
                            placeholder: n === 'DOCKER_HOST' ? 'tcp://host:2375 (blank: local daemon)' : n.startsWith('PRICE_') ? 'USD per 1M tokens' : '',
                            onInput: ev => { edits[n] = ev.target.value; }, style: 'width:100%'
                        })),
                        h('td', { style: 'width:80px' })
                    ]))))]),
                    card('Add a variable', [h('div', { class: 'row' }, [
                        h('input', { placeholder: 'NAME', value: custom.name, onInput: ev => { custom.name = ev.target.value; } }),
                        h('input', { placeholder: 'value', value: custom.value, onInput: ev => { custom.value = ev.target.value; }, style: 'flex:1' })
                    ]), h('p', { class: 'hint' }, 'A name with KEY, TOKEN, SECRET or PASSWORD is a key: memory only. An empty value removes a variable.')]),
                    h('div', { class: 'row' }, [
                        h('button', { class: 'btn primary', type: 'button', onClick: saveAll }, 'Save'),
                        notice('ok', message.value),
                        notice('error', error.value)
                    ])
                ]);
            };
        }
    });

    // ---- checks

    const ChecksPage = defineComponent({
        setup() {
            const checks = ref(null);
            const error = ref('');
            const busy = ref(false);
            async function load() {
                busy.value = true;
                error.value = '';
                try { checks.value = await api('GET', '/api/checks'); } catch (e) { error.value = e.message; }
                busy.value = false;
            }
            onMounted(load);
            async function build() {
                try {
                    const job = await api('POST', '/api/build-cli');
                    store.job = job;
                    go('job', { job: job.id });
                } catch (e) {
                    error.value = e.message;
                }
            }
            return () => {
                const needs = {};
                (store.state.benches || []).forEach(b => b.requires.forEach(r => { (needs[r] = needs[r] || []).push(b.title); }));
                return h('div', [
                    h('h2', 'Checks'),
                    h('p', { class: 'hint' }, 'Repository: ' + store.state.repo),
                    notice('error', error.value),
                    card(null, [
                        checks.value ? h('table', { class: 'list' }, h('tbody', Object.values(checks.value).map(c => h('tr', [
                            h('td', { style: 'width:130px' }, h('strong', c.label)),
                            h('td', { style: 'width:60px' }, h('span', { class: 'badge ' + (c.ok ? 'ok' : 'bad') }, c.ok ? 'ok' : 'missing')),
                            h('td', [c.detail, c.fix ? h('div', { class: 'hint' }, c.fix) : null,
                                needs[c.id] ? h('div', { class: 'hint' }, 'Needed by: ' + needs[c.id].join(', ')) : null])
                        ])))) : h('p', { class: 'hint' }, 'Checking…'),
                        h('div', { class: 'row', style: 'margin-top:10px' }, [
                            h('button', { class: 'btn', type: 'button', disabled: busy.value, onClick: load }, busy.value ? 'Checking…' : 'Check again'),
                            h('button', {
                                class: 'btn', type: 'button', disabled: store.job && store.job.state === 'RUNNING', onClick: build
                            }, 'Build jllm-cli jar')
                        ])
                    ])
                ]);
            };
        }
    });

    // ---- shell

    const App = defineComponent({
        setup() {
            const error = ref('');
            let timer = null;

            async function pollJob() {
                try {
                    const j = await api('GET', '/api/job');
                    store.job = j && j.id ? j : null;
                } catch (e) {
                    // shown on the pages
                }
                timer = setTimeout(pollJob, 3000);
            }

            onMounted(async () => {
                try {
                    store.state = await api('GET', '/api/state');
                    store.job = store.state.job;
                    try { store.activePreset = (await api('GET', '/api/active-preset')).name; } catch (e) { /* none */ }
                    if (store.job && store.job.state === 'RUNNING') go('job', { job: store.job.id });
                } catch (e) {
                    error.value = e.message;
                }
                pollJob();
            });
            onBeforeUnmount(() => clearTimeout(timer));

            return () => {
                if (!store.state) return h('main', notice('error', error.value || 'Loading…'));
                const s = store.state;
                const groups = [];
                const byGroup = {};
                s.benches.forEach(b => {
                    if (!byGroup[b.group]) { byGroup[b.group] = []; groups.push(b.group); }
                    byGroup[b.group].push(b);
                });
                const nav = (page, label, active) => h('button', {
                    class: 'nav' + (active || store.page === page ? ' active' : ''), type: 'button', onClick: () => go(page)
                }, label);
                const benchNav = (b, list) => {
                    if (!b.combo) return nav('bench:' + b.id, b.title);
                    const members = list.filter(o => o.combo === b.combo);
                    if (members[0] !== b) return null;
                    return nav('bench:' + (store.combo[b.combo] || b.id), b.combo,
                        members.some(o => 'bench:' + o.id === store.page));
                };
                let content;
                if (store.page.startsWith('bench:')) {
                    const bench = s.benches.find(b => 'bench:' + b.id === store.page);
                    content = h(BenchPage, { key: bench.id, bench: bench });
                } else if (store.page === 'job') {
                    content = store.viewJob ? h(JobPage, { key: store.viewJob, jobId: store.viewJob }) : h('p', 'No job.');
                } else if (store.page === 'history') {
                    content = h(HistoryPage);
                } else if (store.page === 'runs') {
                    content = h(RunsPage);
                } else if (store.page === 'results') {
                    content = h(ResultsPage);
                } else if (store.page === 'env') {
                    content = h(EnvPage);
                } else {
                    content = h(ChecksPage);
                }
                const j = store.job;
                return h('div', { class: 'shell' }, [
                    h('nav', { class: 'sidebar' }, [
                        h('h1', 'jllm eval runner'),
                        nav('checks', 'Checks'),
                        nav('env', 'Environment'),
                        h('button', { class: 'btn primary', type: 'button', disabled: !store.saver, style: 'margin:6px 0;width:100%',
                            title: store.page.startsWith('bench:') ? 'Save the values of this form as a preset' : store.page === 'env' ? 'Save the environment' : 'Nothing to save on this page',
                            onClick: () => store.saver && store.saver() }, store.page.startsWith('bench:') ? 'Save as preset' : 'Save'),
                        groups.map(g => [h('h3', g), byGroup[g].map(b => benchNav(b, byGroup[g]))]),
                        h('h3', 'Output'),
                        nav('history', 'Jobs'),
                        nav('runs', 'Runs'),
                        nav('results', 'Results'),
                        j ? h('div', { class: 'jobbox' }, [
                            h('div', { class: 'row' }, [badge(j.state), h('strong', j.title)]),
                            h('div', { class: 'hint' }, elapsed(j.startedAt, j.endedAt)),
                            h('a', { href: '#', onClick: e => { e.preventDefault(); go('job', { job: j.id }); } }, 'Show log')
                        ]) : null
                    ]),
                    h('main', [notice('error', error.value), content]),
                    RunnerHelp.dialog()
                ]);
            };
        }
    });

    createApp(App).mount('#app');
})();

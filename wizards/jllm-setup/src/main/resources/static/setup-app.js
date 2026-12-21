(function () {
    'use strict';

    const { h, createApp, defineComponent, reactive, ref, onMounted, KeepAlive } = Vue;
    const S = window.JllmSetup;
    const { field, pathField, select, checkbox, button, notice, card, actions, pickerDialog } = S.ui;

    const hashToken = (location.hash.match(/token=([^&]+)/) || [])[1];
    if (hashToken) {
        history.replaceState(null, '', location.pathname + location.search);
    }
    const token = hashToken ? decodeURIComponent(hashToken) : '';

    S.api = async function api(method, path, body) {
        const response = await fetch(path, {
            method: method,
            headers: { 'X-Setup-Token': token, 'Content-Type': 'application/json' },
            body: body === undefined ? undefined : JSON.stringify(body)
        });
        let data = {};
        try {
            data = await response.json();
        } catch (e) {
            data = {};
        }
        if (!response.ok) {
            const message = response.status === 401
                ? 'The setup link is no longer valid. Open the link printed in the terminal.'
                : (data.message || data.error || 'HTTP ' + response.status);
            const error = new Error(message);
            error.code = data.error;
            error.status = response.status;
            throw error;
        }
        return data;
    };

    S.status = reactive({});
    S.setStatus = function (key, value) {
        S.status[key] = value;
    };

    const STEPS = [
        { key: 'start', title: 'Start', group: 0 },
        { key: 'providers', title: 'Model selection', group: 1 },
        { key: 'plugins', title: 'Plugin list', group: 2 },
        { key: 'integrations', title: 'API and MCP', group: 3 },
        { key: 'catalog', title: 'Docker image catalog', group: 4 },
        { key: 'roles', title: 'Roles', group: 5 },
        { key: 'users', title: 'Users', group: 6 },
        { key: 'review', title: 'Review and apply', group: 7 },
        { key: 'run', title: 'Run command', group: 8 }
    ];

    const LaterStep = defineComponent({
        props: { title: String, note: String },
        setup(props) {
            return () => h('div', [
                h('h2', props.title),
                card(null, [h('p', { class: 'hint' }, 'This step is not built yet (' + props.note + ').')])
            ]);
        }
    });

    const StartScreen = defineComponent({
        emits: ['started'],
        setup(props, { emit }) {
            const options = ref(null);
            const draft = ref(null);
            const source = ref('directory');
            const preset = ref('');
            const directory = ref('');
            const jdbcUrl = ref('');
            const user = ref('');
            const password = ref('');
            const error = ref('');
            const confirmText = ref('');
            const busy = ref(false);

            onMounted(async () => {
                try {
                    options.value = await S.api('GET', '/api/start');
                    draft.value = options.value.draft;
                    const found = options.value.directories.find((d) => d.hasSettings);
                    if (found) {
                        directory.value = found.path;
                    } else if (options.value.directories.length) {
                        directory.value = options.value.directories[0].path;
                    }
                    source.value = draft.value && draft.value.exists ? 'last'
                        : (found ? 'directory' : 'empty');
                } catch (e) {
                    error.value = e.message;
                }
            });

            async function start(confirmed) {
                error.value = '';
                busy.value = true;
                try {
                    await S.api('POST', '/api/start', {
                        source: source.value,
                        preset: source.value === 'preset' ? preset.value : null,
                        directory: source.value === 'directory' ? directory.value : null,
                        jdbcUrl: source.value === 'sql' ? jdbcUrl.value : null,
                        user: source.value === 'sql' ? user.value : null,
                        password: source.value === 'sql' ? password.value : null,
                        confirmOverwrite: confirmed === true
                    });
                    confirmText.value = '';
                    password.value = '';
                    emit('started');
                } catch (e) {
                    if (e.code === 'overwrite_confirmation_required') {
                        confirmText.value = e.message;
                    } else {
                        error.value = e.message;
                    }
                } finally {
                    busy.value = false;
                }
            }

            return () => {
                const exists = draft.value && draft.value.exists;
                const directories = options.value ? options.value.directories : [];
                return h('div', [
                    h('h2', 'Where do we start?'),
                    card('Start source', [
                        exists ? h('label', { class: 'radio-line' }, [
                            h('input', { type: 'radio', name: 'source', checked: source.value === 'last',
                                onChange: () => { source.value = 'last'; } }),
                            h('span', 'Last wizard files (' + draft.value.origin + ', saved ' + draft.value.savedAt + ')')
                        ]) : null,
                        h('label', { class: 'radio-line' }, [
                            h('input', { type: 'radio', name: 'source', checked: source.value === 'directory',
                                onChange: () => { source.value = 'directory'; } }),
                            h('span', 'A jllm folder: a .jllm folder (project ./.jllm or ~/.jllm), or the webauth folder of a web server')
                        ]),
                        source.value === 'directory' ? h('div', { class: 'grid' }, [
                            pathField('Folder', directory.value, (v) => { directory.value = v; }, {
                                placeholder: '/path/to/project/.jllm or /path/to/server/webauth',
                                hint: directories.map((d) => d.path + (d.hasSettings ? ' (settings found)' : ' (none)')).join(' Â· ')
                            })
                        ]) : null,
                        h('label', { class: 'radio-line' }, [
                            h('input', { type: 'radio', name: 'source', checked: source.value === 'sql',
                                onChange: () => { source.value = 'sql'; } }),
                            h('span', 'SQL database')
                        ]),
                        source.value === 'sql' ? h('div', { class: 'grid' }, [
                            field('JDBC URL', jdbcUrl.value, (v) => { jdbcUrl.value = v; },
                                { wide: true, placeholder: 'jdbc:postgresql://host:5432/jllm' }),
                            field('User', user.value, (v) => { user.value = v; }),
                            field('Password', password.value, (v) => { password.value = v; }, { type: 'password' })
                        ]) : null,
                        h('label', { class: 'radio-line' }, [
                            h('input', { type: 'radio', name: 'source', checked: source.value === 'empty',
                                onChange: () => { source.value = 'empty'; } }),
                            h('span', 'Empty, start from nothing')
                        ])
                    ]),
                    card('Or a ready-made setup', [
                        (options.value ? options.value.presets : []).map((p) => {
                            const chosen = source.value === 'preset' && preset.value === p.id;
                            return h('div', { key: p.id }, [
                                h('label', { class: 'radio-line' }, [
                                    h('input', { type: 'radio', name: 'source', checked: chosen,
                                        onChange: () => { source.value = 'preset'; preset.value = p.id; } }),
                                    h('span', p.label)
                                ]),
                                chosen ? h('p', { class: 'hint' }, p.description) : null
                            ]);
                        }),
                        h('p', { class: 'hint' }, 'jllm runs on this machine, not in a container. Every step can be '
                            + 'changed afterwards; the demo passwords are for a first try only.')
                    ]),
                    notice('error', error.value),
                    confirmText.value ? card(null, [
                        notice('warn', confirmText.value),
                        actions([button('Replace the draft', () => start(true), { primary: true, danger: true })])
                    ]) : null,
                    actions([button('Continue', () => start(false), { primary: true, disabled: busy.value })])
                ]);
            };
        }
    });

    const App = defineComponent({
        setup() {
            const draft = ref(null);
            const loading = ref(true);
            const error = ref('');
            const choosing = ref(false);
            const current = ref('start');

            async function refresh() {
                draft.value = await S.api('GET', '/api/draft');
                S.setStatus('review', draft.value.applied ? 'done' : 'pending');
            }

            onMounted(async () => {
                try {
                    await refresh();
                } catch (e) {
                    error.value = e.message;
                } finally {
                    loading.value = false;
                }
            });

            async function started() {
                choosing.value = false;
                current.value = 'start';
                await refresh();
            }

            function move(delta) {
                const index = STEPS.findIndex((s) => s.key === current.value);
                const next = STEPS[index + delta];
                if (next) {
                    current.value = next.key;
                }
            }

            function sidebar() {
                return h('nav', { class: 'sidebar' }, [
                    h('h1', 'jllm setup'),
                    STEPS.map((step) => {
                        const status = S.status[step.key];
                        const mark = status === 'done' ? 'âœ“' : status === 'warn' ? '!' : '';
                        return h('button', {
                            key: step.key,
                            type: 'button',
                            class: ['step', current.value === step.key ? 'current' : ''].join(' '),
                            disabled: !!step.later,
                            title: step.later || '',
                            onClick: () => { current.value = step.key; }
                        }, [
                            h('span', step.group + '. ' + step.title),
                            h('span', { class: 'status ' + (status || '') }, step.later ? 'later' : mark)
                        ]);
                    }),
                    h('div', { class: 'sidebar-foot' }, [
                        button('Change start source', () => { choosing.value = true; })
                    ])
                ]);
            }

            function stepView() {
                const step = STEPS.find((s) => s.key === current.value);
                const component = step.later ? LaterStep : S.components[step.key];
                const props = step.later ? { title: step.title, note: step.later } : {};
                const index = STEPS.indexOf(step);
                S.help.setScope(step.key);
                return h('main', [
                    h(KeepAlive, null, {
                        default: () => h(component, Object.assign({ key: step.key }, props))
                    }),
                    h('div', { class: 'nav' }, [
                        button('Back', () => move(-1), { disabled: index === 0 }),
                        button('Next', () => move(1), { primary: true, disabled: index === STEPS.length - 1 })
                    ])
                ]);
            }

            function page() {
                if (loading.value) {
                    return h('p', { class: 'pad' }, 'Loadingâ€¦');
                }
                if (error.value) {
                    return h('div', { class: 'pad' }, [notice('error', error.value)]);
                }
                if (!draft.value || !draft.value.exists || choosing.value) {
                    S.help.setScope('source');
                    return h('div', { class: 'start-wrap' }, [
                        h(StartScreen, { onStarted: started })
                    ]);
                }
                return h('div', { class: 'shell' }, [sidebar(), stepView()]);
            }

            return () => h('div', [page(), pickerDialog(), S.help.dialog()]);
        }
    });

    createApp(App).mount('#app');
})();

(function () {
    'use strict';

    const { h, defineComponent, reactive, ref, onMounted, onActivated } = Vue;
    const S = window.JllmSetup;
    const { field, select, checkbox, button, notice, card } = S.ui;

    const LEVELS = [
        ['quick', 'Quick start: defaults only, for testing'],
        ['standard', 'Standard: quick start, with warnings on the review step'],
        ['hardened', 'Hardened: applies the securing guide settings and links to the guide']
    ];
    const AUTH = [
        ['password', 'Password'],
        ['oidc', 'OIDC (single sign-on)'],
        ['both', 'Password and OIDC']
    ];

    function toNumber(value) {
        return value === '' || value == null ? null : Number(value);
    }

    S.components.start = defineComponent({
        setup() {
            const form = reactive({
                ui: 'web',
                store: { kind: 'directory', directory: '' },
                level: 'standard',
                authMode: 'password',
                oidc: { issuer: '', clientId: '', publicUrl: '' },
                cleanup: { idleMinutes: '', retentionDays: '' }
            });
            const proposal = ref('');
            const error = ref('');
            const saved = ref('');
            const commandMcp = ref([]);
            const removedMcp = ref([]);

            function apply(data) {
                form.ui = data.ui;
                form.store.kind = data.store.kind;
                form.store.directory = data.store.directory || proposal.value;
                form.level = data.level;
                form.authMode = data.authMode;
                form.oidc.issuer = data.oidc.issuer || '';
                form.oidc.clientId = data.oidc.clientId || '';
                form.oidc.publicUrl = data.oidc.publicUrl || '';
                form.cleanup.idleMinutes = data.cleanup.idleMinutes == null ? '' : data.cleanup.idleMinutes;
                form.cleanup.retentionDays = data.cleanup.retentionDays == null ? '' : data.cleanup.retentionDays;
                commandMcp.value = data.commandMcpToRemove || [];
            }

            async function load() {
                try {
                    const start = await S.api('GET', '/api/start');
                    const first = (start.directories || [])[0];
                    proposal.value = first ? first.path : '';
                    apply(await S.api('GET', '/api/groups/start'));
                    if (!form.store.directory) {
                        form.store.directory = proposal.value;
                    }
                    S.setStatus('start', 'done');
                } catch (e) {
                    error.value = e.message;
                }
            }

            function body() {
                const usesOidc = form.ui === 'web' && (form.authMode === 'oidc' || form.authMode === 'both');
                return {
                    ui: form.ui,
                    store: {
                        kind: form.store.kind,
                        directory: form.store.kind === 'directory' ? form.store.directory : null
                    },
                    level: form.level,
                    authMode: form.ui === 'web' ? form.authMode : null,
                    oidc: usesOidc ? { ...form.oidc } : null,
                    cleanup: {
                        idleMinutes: toNumber(form.cleanup.idleMinutes),
                        retentionDays: toNumber(form.cleanup.retentionDays)
                    }
                };
            }

            async function save() {
                error.value = '';
                saved.value = '';
                try {
                    const state = await S.api('PUT', '/api/groups/start', body());
                    apply(state);
                    removedMcp.value = state.removedMcpServers || [];
                    saved.value = 'Saved';
                    S.setStatus('start', 'done');
                } catch (e) {
                    error.value = e.message;
                    S.setStatus('start', 'warn');
                }
            }

            onMounted(load);
            onActivated(load);

            return () => {
                const web = form.ui === 'web';
                const usesOidc = web && (form.authMode === 'oidc' || form.authMode === 'both');
                const level = LEVELS.find(([v]) => v === form.level);
                return h('div', [
                    h('h2', 'Start'),
                    card('Interface', [
                        h('div', { class: 'grid' }, [
                            select('Interface', form.ui, [['web', 'Web application'], ['cli', 'Command line']],
                                (v) => { form.ui = v; save(); }),
                            select('Where apply writes', form.store.kind, [
                                ['directory', 'A .jllm folder (files)'],
                                ['sql', 'SQL database (web only, asked again at apply)']
                            ], (v) => { form.store.kind = v; save(); },
                                { hint: 'Files are written first; SQL is loaded from them at apply' }),
                            form.store.kind === 'directory'
                                ? field('Folder', form.store.directory, (v) => { form.store.directory = v; },
                                    { wide: true, placeholder: proposal.value, onChange: () => save(),
                                        hint: 'The .jllm folder that apply writes to' })
                                : null
                        ])
                    ]),
                    card('Security level', [
                        select('Main level', form.level, LEVELS, (v) => { form.level = v; save(); },
                            { wide: true, hint: level ? level[1] : '' }),
                        h('p', { class: 'hint' },
                            'The level sets defaults only. Each later step can override them, and the review step ' +
                            'warns on weaker choices.')
                    ]),
                    card('Global Docker cleanup', [
                        h('div', { class: 'grid' }, [
                            field('Idle minutes before a sandbox is cleaned up', form.cleanup.idleMinutes,
                                (v) => { form.cleanup.idleMinutes = v; },
                                { type: 'number', placeholder: 'jllm default', onChange: () => save() }),
                            field('Backup retention, days', form.cleanup.retentionDays,
                                (v) => { form.cleanup.retentionDays = v; },
                                { type: 'number', placeholder: 'jllm default', onChange: () => save() })
                        ]),
                        h('p', { class: 'hint' },
                            'These are the global Docker settings for every role. Roles cannot set their own here.')
                    ]),
                    web ? card('Authentication', [
                        select('Auth mode', form.authMode, AUTH, (v) => { form.authMode = v; save(); },
                            { wide: true, hint: 'Uniform for every user. Written to the startup command, not to the settings' }),
                        usesOidc ? h('div', { class: 'grid' }, [
                            field('Issuer', form.oidc.issuer, (v) => { form.oidc.issuer = v; },
                                { placeholder: 'https://login.example.com', onChange: () => save() }),
                            field('Client id', form.oidc.clientId, (v) => { form.oidc.clientId = v; },
                                { onChange: () => save() }),
                            field('Public URL of jllm', form.oidc.publicUrl, (v) => { form.oidc.publicUrl = v; },
                                { wide: true, placeholder: 'https://jllm.example.com', onChange: () => save() })
                        ]) : null
                    ]) : null,
                    commandMcp.value.length ? notice('warn', 'The web interface does not run command-line MCP servers. '
                        + 'These will be removed automatically when you save: ' + commandMcp.value.join(', ')) : null,
                    removedMcp.value.length ? notice('warn', 'Removed automatically, they need the command-line '
                        + 'interface: ' + removedMcp.value.join(', ')) : null,
                    notice('error', error.value),
                    notice('ok', saved.value),
                    h('div', { class: 'actions' }, [button('Save now', save, { primary: true })])
                ]);
            };
        }
    });
})();

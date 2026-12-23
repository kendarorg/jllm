(function () {
    'use strict';

    const { h, defineComponent, reactive, ref, onMounted, onActivated } = Vue;
    const S = window.JllmSetup;
    const { field, pathField, select, checkbox, button, notice, card } = S.ui;

    const LEVELS = [
        ['quick', 'Quick start: jllm defaults, for testing. Review asks only to confirm the level'],
        ['standard', 'Standard: jllm defaults; review also flags settings weaker than the defaults'],
        ['hardened', 'Hardened: fills in the hardened configuration guide; review flags every weaker setting']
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
                cleanup: { idleMinutes: '', retentionDays: '', keepImages: '', maxWorkspaceMb: '', maxImageMb: '' }
            });
            const proposal = ref('');
            const error = ref('');
            const saved = ref('');
            const commandMcp = ref([]);
            const targetPath = ref('');
            const guide = ref('');

            function markStatus(saved) {
                S.setStatus('start', saved ? 'done' : 'warn');
            }

            function apply(data) {
                targetPath.value = data.targetPath || '';
                guide.value = data.guide || '';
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
                form.cleanup.keepImages = data.cleanup.keepImages == null ? '' : data.cleanup.keepImages;
                form.cleanup.maxWorkspaceMb = data.cleanup.maxWorkspaceMb == null ? '' : data.cleanup.maxWorkspaceMb;
                form.cleanup.maxImageMb = data.cleanup.maxImageMb == null ? '' : data.cleanup.maxImageMb;
                commandMcp.value = data.commandMcpKept || [];
            }

            async function load() {
                try {
                    const start = await S.api('GET', '/api/start');
                    const first = (start.directories || [])[0];
                    proposal.value = first ? first.path : '';
                    const data = await S.api('GET', '/api/groups/start');
                    apply(data);
                    if (!form.store.directory) {
                        form.store.directory = proposal.value;
                    }
                    markStatus(data.saved);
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
                        retentionDays: toNumber(form.cleanup.retentionDays),
                        keepImages: toNumber(form.cleanup.keepImages),
                        maxWorkspaceMb: toNumber(form.cleanup.maxWorkspaceMb),
                        maxImageMb: toNumber(form.cleanup.maxImageMb)
                    }
                };
            }

            async function save() {
                error.value = '';
                saved.value = '';
                try {
                    const state = await S.api('PUT', '/api/groups/start', body());
                    apply(state);
                    saved.value = 'Saved';
                    markStatus(state.saved);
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
                                (v) => {
                                    form.ui = v;
                                    if (v === 'cli') {
                                        form.store.kind = 'directory';
                                        if (form.level === 'hardened') {
                                            form.level = 'standard';
                                        }
                                    }
                                    save().catch(e => { error.value = e.message; });
                                }),
                            select('Where apply writes', form.store.kind, web ? [
                                ['directory', 'Files in a folder'],
                                ['sql', 'SQL database (the connection is asked at apply)']
                            ] : [['directory', 'Files in a folder']], (v) => { form.store.kind = v; save().catch(e => { error.value = e.message; }); },
                                { hint: web ? 'The store the web server will read' : 'The command line reads files only' }),
                            form.store.kind === 'directory'
                                ? pathField('Folder', form.store.directory, (v) => { form.store.directory = v; }, {
                                    placeholder: proposal.value, onChange: () => save(),
                                    hint: web
                                        ? 'Apply writes the web file store into <folder>/webauth (stored-settings.json, '
                                            + 'permissions, users, global-skills); the run command passes it as jllm.webauth-dir.'
                                            + (targetPath.value ? ' Target: ' + targetPath.value : '')
                                        : 'Apply writes <folder>/settings.json, for example a project .jllm folder or ~/.jllm.'
                                            + (targetPath.value ? ' Target: ' + targetPath.value : '')
                                })
                                : null
                        ])
                    ]),
                    card('Security level', [
                        select('Main level', form.level, web ? LEVELS : LEVELS.filter(([v]) => v !== 'hardened'),
                            (v) => { form.level = v; save().catch(e => { error.value = e.message; }); },
                            { wide: true, hint: level ? level[1] : '' }),
                        form.level === 'hardened' && guide.value
                            ? h('p', { class: 'hint' }, 'Guide: ' + guide.value + ' in the jllm documentation. It also lists '
                                + 'what must be set outside jllm (TLS proxy, egress firewall, backups).')
                            : null,
                        h('p', { class: 'hint' },
                            'The level fills in defaults only where nothing is set. Each later step can override them, '
                            + 'and the review step asks to confirm the weaker choices.')
                    ]),
                    card('Global Docker cleanup', [
                        h('div', { class: 'grid' }, [
                            field('Idle minutes before a sandbox is cleaned up', form.cleanup.idleMinutes,
                                (v) => { form.cleanup.idleMinutes = v; },
                                { type: 'number', placeholder: 'jllm default', onChange: () => save() }),
                            field('Backup retention, days', form.cleanup.retentionDays,
                                (v) => { form.cleanup.retentionDays = v; },
                                { type: 'number', placeholder: 'jllm default', onChange: () => save() }),
                            field('Older backup images kept (0 = only the newest)', form.cleanup.keepImages,
                                (v) => { form.cleanup.keepImages = v; },
                                { type: 'number', placeholder: 'jllm default (0)', onChange: () => save() }),
                            field('Workspace backup quota, MB (0 = no limit)', form.cleanup.maxWorkspaceMb,
                                (v) => { form.cleanup.maxWorkspaceMb = v; },
                                { type: 'number', placeholder: 'jllm default (1024)', onChange: () => save(),
                                    hint: 'A sandbox daemon only accepts a restore up to this size, so it always matches '
                                        + 'what a backup is allowed to save.' }),
                            field('Backup image quota, MB (0 = no limit)', form.cleanup.maxImageMb,
                                (v) => { form.cleanup.maxImageMb = v; },
                                { type: 'number', placeholder: 'jllm default (2048)', onChange: () => save() })
                        ]),
                        h('p', { class: 'hint' },
                            'These are the global Docker settings for every role. Roles cannot set their own here.')
                    ]),
                    web ? card('Authentication', [
                        select('Auth mode', form.authMode, AUTH, (v) => { form.authMode = v; save().catch(e => { error.value = e.message; }); },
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
                    commandMcp.value.length ? notice('info', 'The web interface does not run command-line MCP servers. '
                        + 'These stay in the draft for the command line and are not written for the web: '
                        + commandMcp.value.join(', ')) : null,
                    notice('error', error.value),
                    notice('ok', saved.value),
                    h('div', { class: 'actions' }, [button('Save now', save, { primary: true })])
                ]);
            };
        }
    });
})();

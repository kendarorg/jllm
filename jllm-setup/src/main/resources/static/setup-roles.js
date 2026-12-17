(function () {
    'use strict';

    const { h, defineComponent, reactive, ref, computed, onMounted, onActivated } = Vue;
    const S = window.JllmSetup;
    const { field, select, checkbox, button, notice, card, actions } = S.ui;

    const KINDS = [
        ['none', 'None: no files, no shell'],
        ['shared-local', 'Shared local: host processes in the chat folder'],
        ['docker-isolated', 'Docker isolated: hardened container, no network'],
        ['docker-open', 'Docker open: standard container']
    ];
    const DOCKER = ['docker-isolated', 'docker-open'];
    const APPROVALS = [
        ['ask', 'Ask (default): the harness policy'],
        ['always', 'Always ask: no mode waives a question'],
        ['off', 'Off: no approval prompts'],
        ['whitelist', 'Whitelist: the listed tools run without a question']
    ];
    const SCOPES = [['chat', 'Per chat'], ['user', 'Per user']];
    const NETWORKS = [['none', 'No network'], ['default', 'Default network']];
    const PERIODS = [['month', 'Month'], ['week', 'Week'], ['day', 'Day'], ['total', 'Total']];
    const ACTIONS = [['block', 'Block the user when reached'], ['warn', 'Warn only']];
    const LIMITS = [
        ['requestsPerMinute', 'API requests per minute'],
        ['runsPerHour', 'Chat turns and flow runs per hour'],
        ['concurrentRuns', 'Runs in flight at once'],
        ['toolCallsPerDay', 'Tool calls per day, all chats'],
        ['sandboxMinutesPerDay', 'Sandbox minutes per day'],
        ['uploadBytesPerDay', 'Upload bytes per day'],
        ['chats', 'Chats owned in total']
    ];

    function list(text) {
        return String(text || '').split(',').map((s) => s.trim()).filter((s) => s.length > 0);
    }

    function emptyForm() {
        const limits = {};
        LIMITS.forEach(([key]) => { limits[key] = ''; });
        return {
            name: '', tools: '*', approval: 'ask', readOnly: false, unattended: false,
            kind: 'none', scope: 'chat', network: 'none', images: '', defaultImage: '',
            budget: false, limitUsd: '', period: 'month', warnAtPercent: '80', action: 'block',
            limits: limits, toolPerms: '', otherSettings: '{}'
        };
    }

    function permsText(perms) {
        return Object.keys(perms || {}).map((k) => k + '=' + perms[k]).join(', ');
    }

    function parsePerms(text) {
        const out = {};
        list(text).forEach((entry) => {
            const at = entry.indexOf('=');
            const pattern = at < 0 ? '' : entry.slice(0, at).trim();
            const value = at < 0 ? '' : entry.slice(at + 1).trim();
            if (!pattern || !['allow', 'ask', 'deny'].includes(value)) {
                throw new Error('Tool permissions are pattern=allow, pattern=ask or pattern=deny, got "' + entry + '"');
            }
            out[pattern] = value;
        });
        return out;
    }

    function parseOther(text) {
        const trimmed = String(text || '').trim();
        if (!trimmed) {
            return {};
        }
        let value;
        try {
            value = JSON.parse(trimmed);
        } catch (e) {
            throw new Error('Other settings must be valid JSON: ' + e.message);
        }
        if (value === null || typeof value !== 'object' || Array.isArray(value)) {
            throw new Error('Other settings must be a JSON object');
        }
        return value;
    }

    function fromRole(role) {
        const form = emptyForm();
        form.name = role.name;
        form.tools = (role.tools || []).join(', ');
        form.approval = role.approval || 'ask';
        form.readOnly = !!role.readOnly;
        form.unattended = !!role.unattended;
        const sb = role.sandbox;
        if (sb) {
            form.kind = sb.kind || 'none';
            form.scope = sb.scope || 'chat';
            form.network = sb.network || 'none';
            form.images = (sb.images || []).join(', ');
            form.defaultImage = sb.defaultImage || '';
        }
        const budget = role.costBudget;
        if (budget) {
            form.budget = true;
            form.limitUsd = String(budget.limitUsd);
            form.period = budget.period || 'month';
            form.warnAtPercent = String(budget.warnAtPercent);
            form.action = budget.action || 'block';
        }
        LIMITS.forEach(([key]) => {
            const value = role.limits ? role.limits[key] : 0;
            form.limits[key] = value ? String(value) : '';
        });
        form.toolPerms = permsText(role.toolPermissions);
        form.otherSettings = JSON.stringify(role.otherSettings || {}, null, 2);
        return form;
    }

    function toRole(form) {
        const body = {
            name: form.name.trim(),
            tools: list(form.tools),
            approval: form.approval,
            readOnly: form.readOnly,
            unattended: form.unattended
        };
        body.sandbox = null;
        if (form.kind !== 'none') {
            const sandbox = { kind: form.kind };
            if (DOCKER.includes(form.kind)) {
                sandbox.scope = form.scope;
                sandbox.images = list(form.images);
                if (form.defaultImage.trim()) {
                    sandbox.defaultImage = form.defaultImage.trim();
                }
            }
            if (form.kind === 'docker-isolated' || form.kind === 'shared-local') {
                sandbox.network = form.network;
            }
            body.sandbox = sandbox;
        }
        body.costBudget = null;
        if (form.budget) {
            body.costBudget = {
                limitUsd: Number(form.limitUsd),
                period: form.period,
                warnAtPercent: Number(form.warnAtPercent),
                action: form.action
            };
        }
        const limits = {};
        LIMITS.forEach(([key]) => { limits[key] = Number(form.limits[key] || 0); });
        body.limits = Object.values(limits).some((v) => v > 0) ? limits : null;
        body.toolPermissions = parsePerms(form.toolPerms);
        body.otherSettings = parseOther(form.otherSettings);
        return body;
    }

    function describe(role) {
        const kind = role.sandbox ? role.sandbox.kind : 'none';
        const budget = role.costBudget ? ' · ' + role.costBudget.limitUsd + ' USD per ' + role.costBudget.period : '';
        return 'tools ' + role.tools.join(', ') + ' · approval ' + role.approval + ' · sandbox ' + kind + budget;
    }

    S.components.roles = defineComponent({
        setup() {
            const web = ref(true);
            const roles = ref([]);
            const images = ref([]);
            const error = ref('');
            const message = ref('');
            const editing = ref(null);
            const form = reactive(emptyForm());

            const adding = computed(() => editing.value === null);
            const docker = computed(() => DOCKER.includes(form.kind));
            const usesNetwork = computed(() => form.kind === 'docker-isolated' || form.kind === 'shared-local');
            const imageNames = computed(() => images.value.filter((img) =>
                (form.kind === 'docker-isolated' && img.mode === 'isolated')
                || (form.kind === 'docker-open' && img.mode === 'exposed')));

            function show(data) {
                web.value = !!data.web;
                roles.value = data.roles || [];
                images.value = data.images || [];
                S.setStatus('roles', roles.value.length > 0 ? 'done' : 'pending');
            }

            async function load() {
                try {
                    show(await S.api('GET', '/api/groups/roles'));
                } catch (e) {
                    error.value = e.message;
                }
            }

            async function save(next) {
                error.value = '';
                try {
                    show(await S.api('PUT', '/api/groups/roles', { roles: next }));
                    return true;
                } catch (e) {
                    error.value = e.message;
                    S.setStatus('roles', 'warn');
                    return false;
                }
            }

            function resetForm() {
                Object.assign(form, emptyForm());
                editing.value = null;
            }

            async function addOrUpdate() {
                let body;
                try {
                    body = toRole(form);
                } catch (e) {
                    error.value = e.message;
                    return;
                }
                const next = roles.value.slice();
                if (adding.value) {
                    next.push(body);
                } else {
                    next[editing.value] = body;
                }
                if (await save(next)) {
                    message.value = (adding.value ? 'Added ' : 'Updated ') + body.name;
                    resetForm();
                }
            }

            function modify(index) {
                Object.assign(form, fromRole(roles.value[index]));
                editing.value = index;
            }

            async function remove(index) {
                if (editing.value === index) {
                    resetForm();
                }
                await save(roles.value.filter((_, i) => i !== index).map((r) => toRoleBody(r)));
            }

            function toRoleBody(role) {
                return toRole(fromRole(role));
            }

            onMounted(load);
            onActivated(load);

            function listCard() {
                return card('Roles', [
                    roles.value.length === 0
                        ? h('p', { class: 'hint' }, 'None yet. Users get a role from this list.')
                        : h('ul', { class: 'rows' }, roles.value.map((role, index) => h('li', { key: role.name }, [
                            h('div', [
                                h('strong', role.name),
                                h('div', { class: 'meta' }, describe(role))
                            ]),
                            h('div', { class: 'actions' }, [
                                button('Modify', () => modify(index)),
                                button('Remove', () => remove(index), { danger: true })
                            ])
                        ])))
                ]);
            }

            function sandboxFields() {
                const fields = [
                    select('Sandbox', form.kind, KINDS, (v) => { form.kind = v; }, { wide: true })
                ];
                if (docker.value) {
                    fields.push(select('Scope', form.scope, SCOPES, (v) => { form.scope = v; }));
                    fields.push(field('Images', form.images, (v) => { form.images = v; }, {
                        wide: true,
                        placeholder: imageNames.value.map((img) => img.name).join(', ') || 'none in the catalog yet',
                        hint: 'Names from the image catalog (group 4), comma separated'
                    }));
                    fields.push(field('Default image', form.defaultImage, (v) => { form.defaultImage = v; }, {
                        hint: 'Required when more than one image is listed'
                    }));
                }
                if (usesNetwork.value) {
                    fields.push(select('Network', form.network, NETWORKS, (v) => { form.network = v; }));
                }
                return fields;
            }

            function budgetFields() {
                return [
                    checkbox('Set a spend limit for each user', form.budget, (v) => { form.budget = v; }, {
                        hint: 'A dollar budget per user of this role'
                    }),
                    form.budget ? field('Limit (USD)', form.limitUsd, (v) => { form.limitUsd = v; }, { placeholder: '20' }) : null,
                    form.budget ? select('Period', form.period, PERIODS, (v) => { form.period = v; }) : null,
                    form.budget ? field('Warn at (%)', form.warnAtPercent, (v) => { form.warnAtPercent = v; }) : null,
                    form.budget ? select('When reached', form.action, ACTIONS, (v) => { form.action = v; }) : null
                ];
            }

            function formCard() {
                return card(adding.value ? 'Add a role' : 'Modify ' + form.name, [
                    h('div', { class: 'grid' }, [
                        field('Name', form.name, (v) => { form.name = v; }, { placeholder: 'developers' }),
                        field('Tools', form.tools, (v) => { form.tools = v; }, {
                            wide: true, placeholder: '*',
                            hint: 'Tool name patterns, comma separated; * matches any run of characters'
                        }),
                        select('Approval', form.approval, APPROVALS, (v) => { form.approval = v; }, { wide: true })
                    ]),
                    h('div', { class: 'grid' }, [
                        checkbox('Read only', form.readOnly, (v) => { form.readOnly = v; }, {
                            hint: 'Only read-only tools'
                        }),
                        checkbox('Unattended', form.unattended, (v) => { form.unattended = v; }, {
                            hint: 'Nobody answers questions; needs the whitelist approval'
                        })
                    ]),
                    h('h4', 'Tool permissions'),
                    field('Per tool pattern', form.toolPerms, (v) => { form.toolPerms = v; }, {
                        wide: true, placeholder: 'bash=deny, mcp__docs__*=allow',
                        hint: 'pattern=allow (runs unattended), ask (always asked) or deny (never runs), comma separated'
                    }),
                    h('h4', 'Sandbox'),
                    h('div', { class: 'grid' }, sandboxFields()),
                    h('h4', 'Spend limit'),
                    h('div', { class: 'grid' }, budgetFields()),
                    h('h4', 'Other settings'),
                    field('Settings (JSON object)', form.otherSettings, (v) => { form.otherSettings = v; }, {
                        wide: true, multiline: true,
                        hint: 'Features kept as they are, for example {"scoped-instructions": true}. Sandbox, spend and rate limits are set above.'
                    }),
                    h('h4', 'Rate and usage limits'),
                    h('p', { class: 'hint' }, 'Empty or 0 means no limit.'),
                    h('div', { class: 'grid' }, LIMITS.map(([key, label]) =>
                        field(label, form.limits[key], (v) => { form.limits[key] = v; }))),
                    actions([
                        button(adding.value ? 'Add' : 'Save changes', addOrUpdate, {
                            primary: true, disabled: !form.name.trim()
                        }),
                        adding.value ? null : button('Cancel', resetForm)
                    ]),
                    h('p', { class: 'hint' }, 'Roles, sandbox images and limits are checked when you save.')
                ]);
            }

            return () => {
                if (!web.value) {
                    return h('div', [
                        h('h2', 'Roles'),
                        card(null, [h('p', { class: 'hint' },
                            'The command-line interface has one default role. Nothing to set here.')])
                    ]);
                }
                return h('div', [
                    h('h2', 'Roles'),
                    listCard(),
                    formCard(),
                    notice('error', error.value),
                    notice('ok', message.value)
                ]);
            };
        }
    });
})();

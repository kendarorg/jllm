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
            const cli = reactive({ deny: '', ask: '', allow: '', image: '' });
            const rules = reactive({ deny: '', ask: '', allow: '' });
            const catalog = ref({ tools: [], sources: [] });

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
                if (data.cliRole) {
                    cli.deny = (data.cliRole.deny || []).join('\n');
                    cli.ask = (data.cliRole.ask || []).join('\n');
                    cli.allow = (data.cliRole.allow || []).join('\n');
                    cli.image = data.cliRole.image || '';
                }
                if (data.rules) {
                    rules.deny = (data.rules.deny || []).join('\n');
                    rules.ask = (data.rules.ask || []).join('\n');
                    rules.allow = (data.rules.allow || []).join('\n');
                }
                catalog.value = data.catalog || { tools: [], sources: [] };
                S.setStatus('roles', web.value && roles.value.length === 0 ? 'pending' : 'done');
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

            function lines(text) {
                return String(text || '').split('\n').map((s) => s.trim()).filter((s) => s.length > 0);
            }

            async function saveCli() {
                error.value = '';
                message.value = '';
                try {
                    show(await S.api('PUT', '/api/groups/roles', { cliRole: {
                        deny: lines(cli.deny), ask: lines(cli.ask), allow: lines(cli.allow), image: cli.image.trim()
                    } }));
                    message.value = 'Saved the default role';
                } catch (e) {
                    error.value = e.message;
                    S.setStatus('roles', 'warn');
                }
            }

            async function saveRules() {
                error.value = '';
                message.value = '';
                try {
                    show(await S.api('PUT', '/api/groups/roles', { rules: {
                        deny: lines(rules.deny), ask: lines(rules.ask), allow: lines(rules.allow)
                    } }));
                    message.value = 'Saved the tool rules';
                } catch (e) {
                    error.value = e.message;
                    S.setStatus('roles', 'warn');
                }
            }

            /** The deny, ask and allow regex lists of {@code target}. */
            function ruleFields(target) {
                const rule = 'One rule per line: toolRegex or toolRegex(argumentRegex); see the tool list for the '
                    + 'argument each tool matches. ';
                return [
                    field('Deny', target.deny, (v) => { target.deny = v; }, {
                        wide: true, multiline: true, placeholder: 'bash(rm -rf)',
                        hint: rule + 'Never runs; checked first.'
                    }),
                    field('Ask', target.ask, (v) => { target.ask = v; }, {
                        wide: true, multiline: true, placeholder: 'web_fetch',
                        hint: rule + 'Always asked.'
                    }),
                    field('Allow', target.allow, (v) => { target.allow = v; }, {
                        wide: true, multiline: true, placeholder: 'read_file(^src/)',
                        hint: rule + 'Runs without a question.'
                    })
                ];
            }

            function cliCard() {
                return card('Role: default', [
                    h('p', { class: 'hint' }, 'The command line has one role. Sandbox cleanup is global (group 0).'),
                    h('div', { class: 'grid' }, ruleFields(cli).concat([
                        field('Sandbox image', cli.image, (v) => { cli.image = v; }, {
                            wide: true, hint: 'Docker image name, pre-filled with the jllm default image'
                        })
                    ])),
                    actions([button('Save', saveCli, { primary: true, disabled: !cli.image.trim() })])
                ]);
            }

            function rulesCard() {
                return card('Tool rules (all roles)', [
                    h('p', { class: 'hint' }, 'Regular expressions checked on every call, for every role. A deny rule '
                        + 'without an argument hides the tool.'),
                    h('div', { class: 'grid' }, ruleFields(rules)),
                    actions([button('Save rules', saveRules, { primary: true })])
                ]);
            }

            function argumentText(tool) {
                return tool.argument ? tool.argument : 'the whole JSON input';
            }

            function exampleRule(tool) {
                return tool.name + '(' + (tool.argument ? '<regex on ' + tool.argument + '>' : '<regex on the JSON input>') + ')';
            }

            function regexOf(pattern) {
                return pattern.replace(/[.+?^${}()|[\]\\]/g, '\\$&').replace(/\*/g, '.*');
            }

            /* --- adding a rule from the tool list: the clicked item asks for the box (deny, ask, allow) --- */

            // { key, rules (tool regexes), argument (field name or null), arg } of the item waiting for a box
            const picking = ref(null);
            // per source key: { open, loading, error, entries, expanded: { nodePath: true } }
            const trees = reactive({});

            function ruleTarget() {
                return web.value ? rules : cli;
            }

            function pick(key, toolRegexes, argument) {
                const same = picking.value && picking.value.key === key;
                picking.value = same ? null : { key: key, rules: toolRegexes, argument: argument, arg: '' };
            }

            function addRule(kind) {
                const p = picking.value;
                const arg = p.arg.trim();
                const target = ruleTarget();
                const current = lines(target[kind]);
                const added = p.rules.map((tool) => arg ? tool + '(' + arg + ')' : tool)
                    .filter((rule) => !current.includes(rule));
                target[kind] = current.concat(added).join('\n');
                picking.value = null;
                error.value = '';
                const box = kind[0].toUpperCase() + kind.slice(1);
                message.value = (added.length === 0 ? 'Already in ' + box
                    : 'Added ' + (added.length === 1 ? added[0] : added.length + ' rules') + ' to ' + box)
                    + (web.value ? ': press Save rules to keep it' : ': press Save to keep it');
            }

            function pickedText(p) {
                if (p.rules.length === 1) {
                    return [h('code', p.rules[0])];
                }
                const shown = p.rules.slice(0, 3).join(', ') + (p.rules.length > 3 ? ', …' : '');
                return [p.rules.length + ' rules, one per tool (', h('code', shown), ')'];
            }

            /** The box chooser under the item {@code key}, or nothing when another item is picked. */
            function chooser(key) {
                const p = picking.value;
                if (!p || p.key !== key) {
                    return null;
                }
                return h('div', { class: 'rule-chooser' }, [
                    h('span', ['Add '].concat(pickedText(p), [' to:'])),
                    h('input', {
                        class: 'arg', value: p.arg,
                        placeholder: 'argument regex on ' + (p.argument || 'the JSON input') + ' (optional)',
                        onInput: (e) => { p.arg = e.target.value; }
                    }),
                    button('Deny', () => addRule('deny'), { danger: true }),
                    button('Ask', () => addRule('ask')),
                    button('Allow', () => addRule('allow'), { primary: true }),
                    button('Cancel', () => { picking.value = null; })
                ]);
            }

            function pickable(label, onClick) {
                return h('button', { type: 'button', class: 'pick', onClick: onClick }, [h('code', label)]);
            }

            function sourceKey(source) {
                return source.kind + ':' + source.name;
            }

            /** Loads the tools of a source; again each time it is opened: the server or document may have changed. */
            async function loadSource(source) {
                const key = sourceKey(source);
                trees[key] = { open: true, loading: true, error: '', entries: [], expanded: { '': true } };
                try {
                    const listing = await S.api('POST', '/api/roles/tools', { kind: source.kind, name: source.name });
                    trees[key].entries = listing.tools || [];
                    trees[key].error = listing.ok ? '' : listing.message;
                } catch (e) {
                    trees[key].error = e.message;
                }
                trees[key].loading = false;
            }

            /** The entries as a tree: each node has its children by segment and the tools below it. */
            function buildTree(entries) {
                const root = { label: '', path: '', children: {}, tools: [], entry: null };
                entries.forEach((entry) => {
                    let node = root;
                    root.tools.push(entry.tool);
                    entry.path.split('/').filter((s) => s.length > 0).forEach((segment) => {
                        if (!node.children[segment]) {
                            node.children[segment] = {
                                label: segment, path: node.path ? node.path + '/' + segment : segment,
                                children: {}, tools: [], entry: null
                            };
                        }
                        node = node.children[segment];
                        node.tools.push(entry.tool);
                    });
                    node.entry = entry;
                });
                return root;
            }

            /**
             * The tool regexes of a node: the whole source for the root, else one per tool below the node. A REST
             * API tool is named after its operation, not its path: the tools under pets/{id} stand for pets/{id}/*.
             * A rule's tool regex cannot hold '(' (it starts the argument regex), so no alternation.
             */
            function nodeRegexes(source, node) {
                return node.path ? Array.from(new Set(node.tools)) : [regexOf(source.pattern)];
            }

            function treeRows(source, state, node, depth) {
                const key = sourceKey(source) + '#' + node.path;
                const childList = Object.keys(node.children).sort((a, b) => a.localeCompare(b)).map((k) => node.children[k]);
                const open = !!state.expanded[node.path];
                const label = node.path ? node.label : source.name + ' (all tools)';
                const rows = [h('li', { key: key, style: { paddingLeft: (depth * 18) + 'px' } }, [
                    h('div', { class: 'tree-line' }, [
                        childList.length > 0
                            ? h('button', {
                                type: 'button', class: 'twist', 'aria-expanded': open ? 'true' : 'false',
                                onClick: () => { state.expanded[node.path] = !open; }
                            }, open ? '▾' : '▸')
                            : h('span', { class: 'twist' }),
                        pickable(label, () => pick(key, nodeRegexes(source, node), null)),
                        node.entry && node.entry.tool !== node.label ? h('code', { class: 'meta' }, node.entry.tool) : null,
                        node.entry && node.entry.description ? h('span', { class: 'meta' }, node.entry.description) : null
                    ]),
                    chooser(key)
                ])];
                if (open) {
                    childList.forEach((child) => { rows.push(...treeRows(source, state, child, depth + 1)); });
                }
                return rows;
            }

            function sourceTree(source) {
                const state = trees[sourceKey(source)];
                if (!state || !state.open) {
                    return null;
                }
                if (state.loading) {
                    return h('p', { class: 'hint' }, 'Loading the tools of ' + source.name + '…');
                }
                if (state.error) {
                    return notice('warn', state.error);
                }
                if (state.entries.length === 0) {
                    return h('p', { class: 'hint' }, 'No tools pass the allow and deny lists of ' + source.name + '.');
                }
                return h('ul', { class: 'tree' }, treeRows(source, state, buildTree(state.entries), 0));
            }

            /* --- the tool list: one tab for the tools by group, one per source kind with a chooser --- */

            const tab = ref('tools');
            const openGroups = reactive({});

            function toolRows(tool) {
                const key = 'tool:' + tool.name;
                const rows = [
                    h('tr', { key: key, class: 'head' }, [
                        h('td', [pickable(tool.name, () => pick(key, [tool.name], tool.argument))]),
                        h('td', tool.kind || ''),
                        h('td', argumentText(tool)),
                        h('td', [h('code', exampleRule(tool))])
                    ]),
                    h('tr', { key: key + ':desc' }, [h('td', { class: 'desc', colspan: 4 }, tool.description || '')])
                ];
                const choose = chooser(key);
                if (choose) {
                    rows.push(h('tr', { key: key + ':pick' }, [h('td', { colspan: 4 }, [choose])]));
                }
                return rows;
            }

            function toolsTab() {
                const groups = {};
                (catalog.value.tools || []).forEach((tool) => {
                    const group = tool.group || 'Other';
                    (groups[group] = groups[group] || []).push(tool);
                });
                const plugins = (catalog.value.sources || []).filter((s) => s.kind === 'plugin');
                return [
                    h('p', { class: 'hint' }, 'Click a group or a tool to add rules to Deny, Ask or Allow (a group '
                        + 'adds one rule per tool); ▸ opens a group. The tool name in a rule is a regular expression matched against the whole name; the '
                        + 'argument regex is searched in the field shown. Role tool patterns use * instead.'),
                    h('table', { class: 'tool-table' }, [
                        h('thead', [h('tr', [
                            h('th', 'Tool'), h('th', 'Kind'), h('th', 'Argument regex on'), h('th', 'Rule')
                        ])]),
                        h('tbody', Object.keys(groups).sort((a, b) => a.localeCompare(b)).flatMap((group) => {
                            const open = !!openGroups[group];
                            const key = 'group:' + group;
                            const members = groups[group];
                            const fields = Array.from(new Set(members.map((t) => t.argument || 'the JSON input')));
                            const argument = fields.length === 1 ? fields[0] : 'each tool\'s argument';
                            const rows = [h('tr', { key: key, class: 'group' }, [
                                h('td', { colspan: 4 }, [h('div', { class: 'tree-line' }, [
                                    h('button', {
                                        type: 'button', class: 'twist', 'aria-expanded': open ? 'true' : 'false',
                                        'aria-label': (open ? 'Close ' : 'Open ') + group,
                                        onClick: () => { openGroups[group] = !open; }
                                    }, open ? '▾' : '▸'),
                                    h('button', {
                                        type: 'button', class: 'pick',
                                        onClick: () => pick(key, members.map((t) => t.name), argument)
                                    }, group + ' (' + members.length + ' tools)')
                                ])])
                            ])];
                            const choose = chooser(key);
                            if (choose) {
                                rows.push(h('tr', { key: key + ':pick' }, [h('td', { colspan: 4 }, [choose])]));
                            }
                            if (open) {
                                groups[group].forEach((tool) => { rows.push(...toolRows(tool)); });
                            }
                            return rows;
                        }))
                    ]),
                    plugins.length > 0
                        ? h('p', { class: 'hint' }, 'Enabled plugins (' + plugins.map((p) => p.name).join(', ')
                            + ') may add tools whose names are known only when jllm runs.')
                        : null
                ];
            }

            function toggleSource(source) {
                const state = trees[sourceKey(source)];
                if (state && state.open) {
                    state.open = false;
                    return;
                }
                loadSource(source).catch(e => { error.value = e.message; });
            }

            function sourceTab(kind) {
                const sources = (catalog.value.sources || []).filter((s) => s.kind === kind);
                const what = kind === 'mcp' ? 'MCP server' : 'REST API';
                if (sources.length === 0) {
                    return [h('p', { class: 'hint' }, 'No ' + what + ' in group 3 (API and MCP).')];
                }
                return [
                    h('p', { class: 'hint' }, kind === 'mcp'
                        ? 'Open a server to read its tools now, then click one to add a rule; the top node adds all '
                        + 'of them. The argument regex is searched in the whole JSON input.'
                        : 'Open an API to read its operations now, then click a node to add a rule. A tool is named '
                        + 'after its operation, not its path: a path node adds one rule per operation below it. The '
                        + 'argument regex is searched in the whole JSON input.'),
                    h('table', { class: 'tool-table' }, [
                        h('thead', [h('tr', [h('th', what), h('th', 'Role pattern'), h('th', 'Rule regex')])]),
                        h('tbody', sources.flatMap((source) => {
                            const key = sourceKey(source);
                            const open = !!(trees[key] && trees[key].open);
                            const rows = [h('tr', { key: key, class: 'group' }, [
                                h('td', [h('button', {
                                    type: 'button', class: 'pick', 'aria-expanded': open ? 'true' : 'false',
                                    onClick: () => toggleSource(source)
                                }, (open ? '▾ ' : '▸ ') + source.name)]),
                                h('td', [h('code', source.pattern)]),
                                h('td', [h('code', regexOf(source.pattern))])
                            ])];
                            if (open) {
                                rows.push(h('tr', { key: key + ':tree' }, [h('td', { colspan: 3 }, [sourceTree(source)])]));
                            }
                            return rows;
                        }))
                    ])
                ];
            }

            function toolsCard() {
                const tabs = [['tools', 'Tools'], ['mcp', 'MCP servers'], ['api', 'REST APIs']];
                const count = (kind) => (catalog.value.sources || []).filter((s) => s.kind === kind).length;
                return card('Available tools', [
                    h('div', { class: 'tabs', role: 'tablist' }, tabs.map(([key, label]) => h('button', {
                        type: 'button', role: 'tab', class: 'tab' + (tab.value === key ? ' current' : ''),
                        'aria-selected': tab.value === key ? 'true' : 'false',
                        onClick: () => { tab.value = key; picking.value = null; }
                    }, key === 'tools' ? label : label + ' (' + count(key) + ')'))),
                    h('div', { role: 'tabpanel' }, tab.value === 'tools' ? toolsTab() : sourceTab(tab.value))
                ]);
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
                        cliCard(),
                        notice('error', error.value),
                        notice('ok', message.value),
                        toolsCard()
                    ]);
                }
                return h('div', [
                    h('h2', 'Roles'),
                    listCard(),
                    formCard(),
                    rulesCard(),
                    notice('error', error.value),
                    notice('ok', message.value),
                    toolsCard()
                ]);
            };
        }
    });
})();

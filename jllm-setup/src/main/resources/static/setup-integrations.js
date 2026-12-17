(function () {
    'use strict';

    const { h, defineComponent, reactive, ref, computed, onMounted, onActivated } = Vue;
    const S = window.JllmSetup;
    const { field, select, checkbox, button, notice, card, actions } = S.ui;

    const KINDS = [
        ['mcp-http', 'MCP server over HTTP'],
        ['mcp-stdio', 'MCP server started as a command (command-line interface only)'],
        ['rest-url', 'REST API from an OpenAPI address'],
        ['rest-file', 'REST API from an OpenAPI file']
    ];

    function emptyForm() {
        return {
            kind: 'mcp-http', name: '', url: '', command: '', args: '', env: '',
            authHeader: '', oauth: false, baseUrl: '', openApi: '', headers: ''
        };
    }

    function lines(text) {
        return text.split('\n').map((l) => l.trim()).filter((l) => l !== '');
    }

    function pairs(text, what) {
        const out = {};
        lines(text).forEach((line) => {
            const at = line.indexOf('=');
            if (at <= 0) {
                throw new Error(what + ' needs lines like NAME=value, found: ' + line);
            }
            out[line.slice(0, at).trim()] = line.slice(at + 1).trim();
        });
        return out;
    }

    function toEntry(form) {
        const name = form.name.trim();
        if (form.kind === 'mcp-http' || form.kind === 'mcp-stdio') {
            const entry = { name };
            if (form.kind === 'mcp-http') {
                entry.url = form.url.trim();
                if (form.authHeader.trim()) {
                    entry.headers = { Authorization: form.authHeader.trim() };
                }
                if (form.oauth) {
                    entry.oauth = true;
                }
            } else {
                entry.command = form.command.trim();
                const args = form.args.trim();
                if (args) {
                    entry.args = args.split(/\s+/);
                }
                const env = form.env.trim() ? pairs(form.env, 'Environment') : null;
                if (env) {
                    entry.env = env;
                }
            }
            return { list: 'mcpServers', entry };
        }
        const entry = { name };
        if (form.baseUrl.trim()) {
            entry.baseUrl = form.baseUrl.trim();
        }
        if (form.kind === 'rest-url') {
            entry.openApiUrl = form.openApi.trim();
        } else {
            entry.openApiFile = form.openApi.trim();
        }
        if (form.headers.trim()) {
            entry.headers = pairs(form.headers, 'Headers');
        }
        return { list: 'restApis', entry };
    }

    function probeFor(form) {
        if (form.kind === 'mcp-http' || form.kind === 'mcp-stdio') {
            return { path: '/api/probe/mcp', body: toEntry(form).entry };
        }
        return { path: '/api/probe/openapi', body: toEntry(form).entry };
    }

    function fromEntry(list, entry) {
        const form = emptyForm();
        form.name = entry.name || '';
        if (list === 'mcpServers') {
            if (entry.command) {
                form.kind = 'mcp-stdio';
                form.command = entry.command;
                form.args = (entry.args || []).join(' ');
                form.env = Object.entries(entry.env || {}).map(([k, v]) => k + '=' + v).join('\n');
            } else {
                form.kind = 'mcp-http';
                form.url = entry.url || '';
                form.authHeader = (entry.headers && entry.headers.Authorization) || '';
                form.oauth = !!entry.oauth;
            }
        } else {
            form.kind = entry.openApiUrl ? 'rest-url' : 'rest-file';
            form.baseUrl = entry.baseUrl || '';
            form.openApi = entry.openApiUrl || entry.openApiFile || '';
            form.headers = Object.entries(entry.headers || {}).map(([k, v]) => k + '=' + v).join('\n');
        }
        return form;
    }

    S.components.integrations = defineComponent({
        setup() {
            const mcp = ref([]);
            const rest = ref([]);
            const error = ref('');
            const message = ref('');
            const editing = ref(null);
            const form = reactive(emptyForm());
            const test = reactive({ state: 'idle', message: '', tested: '' });

            const commandLine = ref(false);
            const willBeRemoved = ref([]);
            const removed = ref([]);
            const kinds = computed(() => KINDS.filter(([v]) => v !== 'mcp-stdio' || commandLine.value));
            const isMcp = computed(() => form.kind.startsWith('mcp'));
            const candidate = computed(() => {
                try {
                    return toEntry(form);
                } catch (e) {
                    return null;
                }
            });
            const canAdd = computed(() => test.state === 'ok' && candidate.value !== null
                && test.tested === JSON.stringify(candidate.value) && candidate.value.entry.name !== '');

            function show(data) {
                commandLine.value = !!data.commandLineMcp;
                willBeRemoved.value = data.removedOnSave || [];
                mcp.value = data.mcpServers || [];
                rest.value = data.restApis || [];
                S.setStatus('integrations', mcp.value.length + rest.value.length > 0 ? 'done' : 'pending');
            }

            async function load() {
                try {
                    show(await S.api('GET', '/api/groups/integrations'));
                } catch (e) {
                    error.value = e.message;
                }
            }

            async function save(nextMcp, nextRest) {
                error.value = '';
                message.value = '';
                try {
                    const state = await S.api('PUT', '/api/groups/integrations', { mcpServers: nextMcp, restApis: nextRest });
                    show(state);
                    removed.value = state.removedMcpServers || [];
                    return true;
                } catch (e) {
                    error.value = e.message;
                    S.setStatus('integrations', 'warn');
                    return false;
                }
            }

            function resetForm() {
                Object.assign(form, emptyForm());
                editing.value = null;
                test.state = 'idle';
                test.message = '';
                test.tested = '';
            }

            async function runTest() {
                const current = candidate.value;
                if (!current) {
                    return;
                }
                const probe = probeFor(form);
                test.state = 'running';
                test.message = '';
                test.tested = '';
                try {
                    const result = await S.api('POST', probe.path, probe.body);
                    test.state = result.ok ? 'ok' : 'fail';
                    test.message = result.message;
                    test.tested = result.ok ? JSON.stringify(current) : '';
                } catch (e) {
                    test.state = 'fail';
                    test.message = e.message;
                }
            }

            async function addOrUpdate() {
                const current = candidate.value;
                const original = editing.value;
                const lists = { mcpServers: mcp.value.slice(), restApis: rest.value.slice() };
                if (original && original.list === current.list) {
                    lists[current.list][original.index] = current.entry;
                } else {
                    if (original) {
                        lists[original.list].splice(original.index, 1);
                    }
                    lists[current.list].push(current.entry);
                }
                if (await save(lists.mcpServers, lists.restApis)) {
                    message.value = (original ? 'Updated ' : 'Added ') + current.entry.name;
                    resetForm();
                }
            }

            function modify(list, index) {
                const entry = (list === 'mcpServers' ? mcp.value : rest.value)[index];
                Object.assign(form, fromEntry(list, entry));
                editing.value = { list, index };
                test.state = 'idle';
                test.message = '';
                test.tested = '';
            }

            async function remove(list, index) {
                const nextMcp = list === 'mcpServers' ? mcp.value.filter((_, i) => i !== index) : mcp.value.slice();
                const nextRest = list === 'restApis' ? rest.value.filter((_, i) => i !== index) : rest.value.slice();
                if (editing.value && editing.value.list === list && editing.value.index === index) {
                    resetForm();
                }
                await save(nextMcp, nextRest);
            }

            onMounted(load);
            onActivated(load);

            function entryLine(list, entry) {
                if (list === 'mcpServers') {
                    return entry.url ? entry.url + (entry.oauth ? ' · OAuth, sign in at first run' : '')
                        : 'command: ' + entry.command;
                }
                return (entry.openApiUrl || entry.openApiFile) + (entry.baseUrl ? ' · base ' + entry.baseUrl : '');
            }

            function listCard(title, list, items) {
                return card(title, [
                    items.length === 0
                        ? h('p', { class: 'hint' }, 'None yet.')
                        : h('ul', { class: 'rows' }, items.map((entry, index) => h('li', { key: entry.name }, [
                            h('div', [
                                h('strong', entry.name),
                                h('div', { class: 'meta mono' }, entryLine(list, entry))
                            ]),
                            h('div', { class: 'actions' }, [
                                button('Modify', () => modify(list, index)),
                                button('Remove', () => remove(list, index), { danger: true })
                            ])
                        ])))
                ]);
            }

            return () => {
                const adding = editing.value === null;
                const probeLabel = isMcp.value ? 'Test the MCP server' : 'Test the OpenAPI document';
                return h('div', [
                    h('h2', 'API and MCP'),
                    willBeRemoved.value.length ? notice('warn', 'The web interface does not run command-line MCP '
                        + 'servers. These will be removed automatically when you save: ' + willBeRemoved.value.join(', ')) : null,
                    removed.value.length ? notice('warn', 'Removed automatically, they need the command-line '
                        + 'interface: ' + removed.value.join(', ')) : null,
                    listCard('MCP servers', 'mcpServers', mcp.value),
                    listCard('REST APIs', 'restApis', rest.value),
                    card(adding ? 'Add an API or MCP server' : 'Modify ' + form.name, [
                        h('div', { class: 'grid' }, [
                            select('Kind', form.kind, kinds.value, (v) => { form.kind = v; test.state = 'idle'; }, { wide: true }),
                            field('Name', form.name, (v) => { form.name = v; test.state = 'idle'; },
                                {
                                    placeholder: 'docs',
                                    hint: form.name.trim() && !/^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/.test(form.name.trim())
                                        ? 'Invalid: use letters, digits, ".", "_" or "-" only (no spaces), up to 64 characters'
                                        : 'Letters, digits, ".", "_" or "-", no spaces'
                                }),
                            isMcp.value && form.kind === 'mcp-http' ? field('Server URL', form.url,
                                (v) => { form.url = v; test.state = 'idle'; }, { placeholder: 'https://mcp.example.com/mcp' }) : null,
                            isMcp.value && form.kind === 'mcp-http' ? field('Authorization header', form.authHeader,
                                (v) => { form.authHeader = v; test.state = 'idle'; },
                                { placeholder: 'Bearer ${DOCS_TOKEN}', hint: 'Reference an environment variable; the value is never stored' }) : null,
                            isMcp.value && form.kind === 'mcp-http' ? checkbox('Uses OAuth', form.oauth,
                                (v) => { form.oauth = v; test.state = 'idle'; },
                                { hint: 'Sign in at the first run' }) : null,
                            isMcp.value && form.kind === 'mcp-stdio' ? field('Command', form.command,
                                (v) => { form.command = v; test.state = 'idle'; }, { placeholder: 'npx' }) : null,
                            isMcp.value && form.kind === 'mcp-stdio' ? field('Arguments', form.args,
                                (v) => { form.args = v; test.state = 'idle'; },
                                { placeholder: '-y @example/mcp-server', hint: 'Separated by spaces' }) : null,
                            isMcp.value && form.kind === 'mcp-stdio' ? field('Environment', form.env,
                                (v) => { form.env = v; test.state = 'idle'; },
                                { multiline: true, wide: true, placeholder: 'DOCS_TOKEN=${DOCS_TOKEN}',
                                    hint: 'One NAME=value per line; secret names must reference ${VARIABLE}' }) : null,
                            !isMcp.value ? field('OpenAPI address or file', form.openApi,
                                (v) => { form.openApi = v; test.state = 'idle'; },
                                { wide: true, placeholder: form.kind === 'rest-url'
                                        ? 'https://api.example.com/openapi.json' : '/path/to/openapi.yaml' }) : null,
                            !isMcp.value ? field('Base URL', form.baseUrl,
                                (v) => { form.baseUrl = v; test.state = 'idle'; },
                                { placeholder: 'optional, taken from the document' }) : null,
                            !isMcp.value ? field('Headers', form.headers,
                                (v) => { form.headers = v; test.state = 'idle'; },
                                { multiline: true, wide: true, placeholder: 'Authorization=Bearer ${ORDERS_TOKEN}',
                                    hint: 'One NAME=value per line; secret names must reference ${VARIABLE}' }) : null
                        ]),
                        actions([
                            button(probeLabel, runTest, { disabled: !candidate.value || test.state === 'running' }),
                            button(adding ? 'Add' : 'Save changes', addOrUpdate, { primary: true, disabled: !canAdd.value }),
                            adding ? null : button('Cancel', resetForm)
                        ]),
                        test.state === 'running' ? notice('info', 'Testing…') : null,
                        test.state === 'ok' ? notice('ok', test.message) : null,
                        test.state === 'fail' ? notice('error', test.message) : null,
                        h('p', { class: 'hint' }, 'An entry is added only after its reachability test passes.')
                    ]),
                    notice('error', error.value),
                    notice('ok', message.value)
                ]);
            };
        }
    });
})();

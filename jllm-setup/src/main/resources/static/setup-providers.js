(function () {
    'use strict';

    const { h, defineComponent, reactive, ref, computed, onMounted, onActivated } = Vue;
    const S = window.JllmSetup;
    const { field, select, button, notice, card, actions } = S.ui;

    const TYPES = [
        ['anthropic', 'Anthropic'],
        ['openai', 'OpenAI'],
        ['gemini', 'Gemini'],
        ['ollama', 'Ollama (local, no key)'],
        ['litellm', 'LiteLLM proxy']
    ];
    const NO_KEY = ['ollama'];

    function emptyForm() {
        return { name: '', type: 'anthropic', baseUrl: '', model: '', apiKeyEnv: 'ANTHROPIC_API_KEY' };
    }

    function defaultEnv(type) {
        return NO_KEY.includes(type) ? '' : type.toUpperCase() + '_API_KEY';
    }

    function fromEntry(entry) {
        const match = /^\$\{([A-Za-z_][A-Za-z0-9_]*)}$/.exec(entry.apiKey || '');
        return {
            name: entry.name || '',
            type: entry.type || 'anthropic',
            baseUrl: entry.baseUrl || '',
            model: entry.model || '',
            apiKeyEnv: match ? match[1] : ''
        };
    }

    function toProvider(form) {
        const provider = { name: form.name.trim(), type: form.type };
        if (form.baseUrl.trim()) {
            provider.baseUrl = form.baseUrl.trim();
        }
        if (form.model.trim()) {
            provider.model = form.model.trim();
        }
        if (form.apiKeyEnv.trim() && !NO_KEY.includes(form.type)) {
            provider.apiKey = '${' + form.apiKeyEnv.trim() + '}';
        }
        return provider;
    }

    S.components.providers = defineComponent({
        setup() {
            const list = ref([]);
            const defaultName = ref(null);
            const error = ref('');
            const message = ref('');
            const editing = ref(null);
            const form = reactive(emptyForm());
            const test = reactive({ state: 'idle', message: '', tested: '' });

            const candidate = computed(() => toProvider(form));
            const canAdd = computed(() => test.state === 'ok' && test.tested === JSON.stringify(candidate.value)
                && candidate.value.name !== '');

            function show(data) {
                list.value = data.providers || [];
                defaultName.value = data.defaultProvider || null;
                S.setStatus('providers', list.value.length ? 'done' : 'pending');
            }

            async function load() {
                try {
                    show(await S.api('GET', '/api/groups/providers'));
                } catch (e) {
                    error.value = e.message;
                }
            }

            async function save(providers, def) {
                error.value = '';
                message.value = '';
                try {
                    show(await S.api('PUT', '/api/groups/providers', { providers, defaultProvider: def }));
                    return true;
                } catch (e) {
                    error.value = e.message;
                    S.setStatus('providers', 'warn');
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
                const provider = candidate.value;
                test.state = 'running';
                test.message = '';
                test.tested = '';
                try {
                    const result = await S.api('POST', '/api/probe/provider', provider);
                    test.state = result.ok ? 'ok' : 'fail';
                    test.message = result.message;
                    test.tested = result.ok ? JSON.stringify(provider) : '';
                } catch (e) {
                    test.state = 'fail';
                    test.message = e.message;
                }
            }

            async function addOrUpdate() {
                const provider = candidate.value;
                const next = editing.value === null
                    ? list.value.concat([provider])
                    : list.value.map((p, i) => (i === editing.value ? provider : p));
                const renamedDefault = editing.value !== null && defaultName.value === list.value[editing.value].name
                    ? provider.name : defaultName.value;
                if (await save(next, renamedDefault)) {
                    message.value = (editing.value === null ? 'Added ' : 'Updated ') + provider.name;
                    resetForm();
                }
            }

            function modify(index) {
                Object.assign(form, fromEntry(list.value[index]));
                editing.value = index;
                test.state = 'idle';
                test.message = '';
                test.tested = '';
            }

            async function remove(index) {
                const removed = list.value[index];
                const next = list.value.filter((_, i) => i !== index);
                const keep = next.some((p) => p.name === defaultName.value) ? defaultName.value
                    : (next.length ? next[0].name : null);
                if (editing.value === index) {
                    resetForm();
                }
                await save(next, removed.name === defaultName.value ? keep : defaultName.value);
            }

            async function setDefault(name) {
                await save(list.value, name);
            }

            onMounted(load);
            onActivated(load);

            function onType(value) {
                form.type = value;
                form.apiKeyEnv = defaultEnv(value);
                test.state = 'idle';
                test.tested = '';
            }

            function entryLine(p) {
                const key = p.apiKey ? p.apiKey : (NO_KEY.includes(p.type) ? 'no key' : 'key not set');
                return [p.type, p.model || 'default model', key].join(' · ');
            }

            return () => {
                const adding = editing.value === null;
                const keyless = NO_KEY.includes(form.type);
                return h('div', [
                    h('h2', 'Model selection'),
                    card('Providers', [
                        list.value.length === 0
                            ? h('p', { class: 'hint' }, 'No provider yet. Add at least one below.')
                            : h('ul', { class: 'rows' }, list.value.map((p, index) => h('li', { key: p.name }, [
                                h('div', [
                                    h('div', [h('strong', p.name), p.name === defaultName.value
                                        ? h('span', { class: 'hint' }, '  default') : null]),
                                    h('div', { class: 'meta mono' }, entryLine(p))
                                ]),
                                h('div', { class: 'actions' }, [
                                    p.name === defaultName.value ? null
                                        : button('Make default', () => setDefault(p.name)),
                                    button('Modify', () => modify(index)),
                                    button('Remove', () => remove(index), { danger: true })
                                ])
                            ])))
                    ]),
                    card(adding ? 'Add a provider' : 'Modify ' + form.name, [
                        h('div', { class: 'grid' }, [
                            field('Name', form.name, (v) => { form.name = v; test.state = 'idle'; },
                                { placeholder: 'claude', hint: 'Shown in the list and used by agents' }),
                            select('Type', form.type, TYPES, onType),
                            field('Model', form.model, (v) => { form.model = v; test.state = 'idle'; },
                                { placeholder: 'optional, the type default' }),
                            field('Base URL', form.baseUrl, (v) => { form.baseUrl = v; test.state = 'idle'; },
                                { placeholder: 'optional, the type default' }),
                            keyless ? null : field('API key environment variable', form.apiKeyEnv,
                                (v) => { form.apiKeyEnv = v.replace(/[^A-Za-z0-9_]/g, ''); test.state = 'idle'; },
                                {
                                    wide: true,
                                    hint: 'jllm stores only ${' + (form.apiKeyEnv || 'NAME') + '}. Export the key '
                                        + 'in the shell that runs the setup and jllm: export '
                                        + (form.apiKeyEnv || 'NAME') + '=<your key>'
                                })
                        ]),
                        actions([
                            button('Test connection', runTest, { disabled: !form.name.trim() || test.state === 'running' }),
                            button(adding ? 'Add provider' : 'Save changes', addOrUpdate,
                                { primary: true, disabled: !canAdd.value }),
                            adding ? null : button('Cancel', resetForm)
                        ]),
                        test.state === 'running' ? notice('info', 'Testing the connection…') : null,
                        test.state === 'ok' ? notice('ok', 'Connected: ' + test.message) : null,
                        test.state === 'fail' ? notice('error', test.message) : null,
                        h('p', { class: 'hint' }, 'A provider is added only after its connection test passes.')
                    ]),
                    notice('error', error.value),
                    notice('ok', message.value)
                ]);
            };
        }
    });
})();

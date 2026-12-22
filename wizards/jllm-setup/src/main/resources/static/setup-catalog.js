(function () {
    'use strict';

    const { h, defineComponent, reactive, ref, computed, onMounted, onActivated } = Vue;
    const S = window.JllmSetup;
    const { field, select, button, notice, card, actions } = S.ui;

    const MODES = [
        ['isolated', 'Isolated: no network (for docker-isolated roles)'],
        ['exposed', 'Exposed: with network (for docker-open roles)']
    ];

    function emptyForm() {
        return { name: '', image: '', digest: '', mode: 'isolated' };
    }

    function referenceOf(entry) {
        if (!entry.digest || entry.image.includes('@')) {
            return entry.image;
        }
        return entry.image + '@' + entry.digest;
    }

    function toEntry(form) {
        const entry = {
            name: form.name.trim(),
            image: form.image.trim(),
            mode: form.mode
        };
        const digest = form.digest.trim();
        if (digest) {
            entry.digest = digest;
        }
        return entry;
    }

    function fromEntry(entry) {
        return {
            name: entry.name || '',
            image: entry.image || '',
            digest: entry.digest || '',
            mode: entry.mode || 'isolated'
        };
    }

    S.components.catalog = defineComponent({
        setup() {
            const web = ref(true);
            const images = ref([]);
            const error = ref('');
            const message = ref('');
            const editing = ref(null);
            const form = reactive(emptyForm());
            const check = reactive({ state: 'idle', message: '' });

            const candidate = computed(() => {
                const entry = toEntry(form);
                return entry.name && entry.image ? entry : null;
            });
            const adding = computed(() => editing.value === null);

            function show(data) {
                web.value = !!data.web;
                images.value = data.images || [];
                S.setStatus('catalog', images.value.length > 0 ? 'done' : 'pending');
            }

            async function load() {
                try {
                    show(await S.api('GET', '/api/groups/catalog'));
                } catch (e) {
                    error.value = e.message;
                }
            }

            async function save(next) {
                error.value = '';
                try {
                    show(await S.api('PUT', '/api/groups/catalog', { images: next }));
                    return true;
                } catch (e) {
                    error.value = e.message;
                    S.setStatus('catalog', 'warn');
                    return false;
                }
            }

            function resetForm() {
                Object.assign(form, emptyForm());
                editing.value = null;
                check.state = 'idle';
                check.message = '';
            }

            async function dockerCheck(entry) {
                check.state = 'running';
                check.message = '';
                try {
                    const result = await S.api('POST', '/api/probe/docker', entry);
                    check.state = result.ok ? 'ok' : 'warn';
                    check.message = result.message;
                } catch (e) {
                    check.state = 'warn';
                    check.message = e.message;
                }
            }

            async function addOrUpdate() {
                const entry = candidate.value;
                if (!entry) {
                    return;
                }
                await dockerCheck(entry);
                const next = images.value.slice();
                if (editing.value === null) {
                    next.push(entry);
                } else {
                    next[editing.value] = entry;
                }
                if (await save(next)) {
                    message.value = (adding.value ? 'Added ' : 'Updated ') + entry.name;
                    resetForm();
                }
            }

            function modify(index) {
                Object.assign(form, fromEntry(images.value[index]));
                editing.value = index;
                check.state = 'idle';
                check.message = '';
            }

            async function remove(index) {
                if (editing.value === index) {
                    resetForm();
                }
                const next = images.value.filter((_, i) => i !== index);
                await save(next);
            }

            onMounted(load);
            onActivated(load);

            function catalogCard() {
                return card('Images allowed for docker roles', [
                    images.value.length === 0
                        ? h('p', { class: 'hint' }, 'None yet. Roles can only use images listed here.')
                        : h('ul', { class: 'rows' }, images.value.map((entry, index) => h('li', { key: entry.name }, [
                            h('div', [
                                h('strong', entry.name + ' · ' + entry.mode),
                                h('div', { class: 'meta mono' }, referenceOf(entry)),
                                entry.digest ? null : h('div', { class: 'hint' },
                                    'Not pinned by digest: a tag can move. Pin it when you can.')
                            ]),
                            h('div', { class: 'actions' }, [
                                button('Modify', () => modify(index)),
                                button('Remove', () => remove(index), { danger: true })
                            ])
                        ])))
                ]);
            }

            function formCard() {
                return card(adding.value ? 'Add an image' : 'Modify ' + form.name, [
                    h('div', { class: 'grid' }, [
                        field('Name', form.name, (v) => { form.name = v; check.state = 'idle'; },
                            { placeholder: 'tools', hint: 'Roles pick the image by this name' }),
                        select('Mode', form.mode, MODES, (v) => { form.mode = v; check.state = 'idle'; },
                            { wide: true, hint: 'Isolated for hardened roles, exposed when the role needs network' }),
                        field('Image', form.image, (v) => { form.image = v; check.state = 'idle'; },
                            { wide: true, placeholder: 'ghcr.io/example/tools:1.4',
                                hint: 'Repository and tag, or repository@sha256:...' }),
                        field('Digest (optional)', form.digest, (v) => { form.digest = v; check.state = 'idle'; },
                            { wide: true, placeholder: 'sha256:<64 hex digits>',
                                hint: 'Pins the image so a tag cannot move under the role' })
                    ]),
                    actions([
                        button(adding.value ? 'Add' : 'Save changes', addOrUpdate,
                            { primary: true, disabled: !candidate.value || check.state === 'running' }),
                        adding.value ? null : button('Cancel', resetForm)
                    ]),
                    check.state === 'running' ? notice('info', 'Checking Docker…') : null,
                    check.state === 'ok' ? notice('ok', check.message) : null,
                    check.state === 'warn' ? notice('warn', check.message + ' The entry is added anyway; '
                        + 'it can still fail at the first run.') : null,
                    h('p', { class: 'hint' }, 'The Docker check runs when you add or save an entry. It warns and never blocks.')
                ]);
            }

            return () => {
                if (!web.value) {
                    return h('div', [
                        h('h2', 'Docker image catalog'),
                        card(null, [h('p', { class: 'hint' },
                            'The command-line interface does not use the image catalog. Nothing to set here.')])
                    ]);
                }
                return h('div', [
                    h('h2', 'Docker image catalog'),
                    catalogCard(),
                    formCard(),
                    notice('error', error.value),
                    notice('ok', message.value)
                ]);
            };
        }
    });
})();

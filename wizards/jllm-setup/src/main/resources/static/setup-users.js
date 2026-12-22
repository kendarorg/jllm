(function () {
    'use strict';

    const { h, defineComponent, reactive, ref, computed, onMounted, onActivated } = Vue;
    const S = window.JllmSetup;
    const { field, select, button, notice, card, actions } = S.ui;

    function emptyForm() {
        return { id: '', name: '', role: 'admin', email: '', expiresAt: '', password: '', disabledTools: '', disabledSkills: '' };
    }

    function fromUser(user) {
        return {
            id: user.id,
            name: user.name || '',
            role: user.role,
            email: user.email || '',
            expiresAt: user.expiresAt || '',
            password: '',
            disabledTools: (user.disabledTools || []).join(', '),
            disabledSkills: (user.disabledSkills || []).join(', ')
        };
    }

    function list(text) {
        return String(text || '').split(',').map((s) => s.trim()).filter((s) => s.length > 0);
    }

    function toBody(form) {
        const body = {
            id: form.id.trim(),
            name: form.name.trim(),
            role: form.role,
            email: form.email.trim(),
            expiresAt: form.role === 'admin' ? '' : form.expiresAt.trim(),
            disabledTools: list(form.disabledTools),
            disabledSkills: list(form.disabledSkills)
        };
        if (form.password) {
            body.password = form.password;
        }
        return body;
    }

    S.components.users = defineComponent({
        setup() {
            const web = ref(true);
            const authMode = ref('password');
            const roles = ref(['admin']);
            const users = ref([]);
            const error = ref('');
            const message = ref('');
            const editing = ref(null);
            const form = reactive(emptyForm());

            const adding = computed(() => editing.value === null);
            const oidc = computed(() => authMode.value === 'oidc');
            const passwordHint = computed(() => adding.value
                ? 'Required for a new account. It is the user\'s password from the first sign-in: jllm does not ask to change it.'
                : 'Leave empty to keep the current password');

            function show(data) {
                web.value = !!data.web;
                authMode.value = data.authMode || 'password';
                roles.value = data.roles || ['admin'];
                users.value = data.users || [];
                S.setStatus('users', users.value.length > 0 ? 'done' : 'pending');
            }

            async function load() {
                try {
                    show(await S.api('GET', '/api/groups/users'));
                } catch (e) {
                    error.value = e.message;
                }
            }

            async function save(next) {
                error.value = '';
                try {
                    show(await S.api('PUT', '/api/groups/users', { users: next }));
                    return true;
                } catch (e) {
                    error.value = e.message;
                    S.setStatus('users', 'warn');
                    return false;
                }
            }

            function resetForm() {
                Object.assign(form, emptyForm());
                editing.value = null;
            }

            async function addOrUpdate() {
                const body = toBody(form);
                const next = users.value.map((u) => toBody(fromUser(u)));
                if (adding.value) {
                    next.push(body);
                } else {
                    next[editing.value] = body;
                }
                if (await save(next)) {
                    message.value = (adding.value ? 'Added ' : 'Updated ') + body.id;
                    resetForm();
                }
            }

            function modify(index) {
                Object.assign(form, fromUser(users.value[index]));
                editing.value = index;
            }

            async function remove(index) {
                if (editing.value === index) {
                    resetForm();
                }
                await save(users.value.filter((_, i) => i !== index).map((u) => toBody(fromUser(u))));
            }

            onMounted(load);
            onActivated(load);

            function listCard() {
                return card('Users', [
                    users.value.length === 0
                        ? h('p', { class: 'hint' }, oidc.value
                            ? 'None yet. With OIDC, users are created at their first sign-in.'
                            : 'None yet.')
                        : h('ul', { class: 'rows' }, users.value.map((user, index) => h('li', { key: user.id }, [
                            h('div', [
                                h('strong', user.id + ' · ' + user.role),
                                h('div', { class: 'meta' }, [user.name, user.email, user.expiresAt
                                    ? 'expires ' + user.expiresAt : 'no expiry'].filter(Boolean).join(' · '))
                            ]),
                            h('div', { class: 'actions' }, [
                                button('Modify', () => modify(index)),
                                button('Remove', () => remove(index), { danger: true })
                            ])
                        ])))
                ]);
            }

            function formCard() {
                return card(adding.value ? 'Add a user' : 'Modify ' + form.id, [
                    h('div', { class: 'grid' }, [
                        field('User id', form.id, (v) => { form.id = v; }, {
                            placeholder: 'alice', disabled: !adding.value,
                            hint: '1 to 64 of a-z, 0-9, _ or -'
                        }),
                        field('Name', form.name, (v) => { form.name = v; }, { placeholder: 'Alice' }),
                        select('Role', form.role, roles.value.map((r) => [r, r]), (v) => { form.role = v; }),
                        field('Email', form.email, (v) => { form.email = v; }, { type: 'email' }),
                        form.role === 'admin' ? null : field('Expiry', form.expiresAt, (v) => { form.expiresAt = v; }, {
                            wide: true, placeholder: '2027-06-30T00:00:00Z',
                            hint: 'ISO-8601 instant. Empty = never expires'
                        }),
                        field('Disabled tools', form.disabledTools, (v) => { form.disabledTools = v; }, {
                            wide: true, placeholder: 'bash, mcp__*',
                            hint: 'Tool name patterns this user cannot use, comma separated'
                        }),
                        field('Disabled skills', form.disabledSkills, (v) => { form.disabledSkills = v; }, {
                            wide: true, hint: 'Skill names this user cannot use, comma separated'
                        }),
                        oidc.value ? null : field('Password', form.password, (v) => { form.password = v; }, {
                            type: 'password', wide: true, hint: passwordHint.value
                        })
                    ]),
                    actions([
                        button(adding.value ? 'Add' : 'Save changes', addOrUpdate, {
                            primary: true, disabled: !form.id.trim()
                        }),
                        adding.value ? null : button('Cancel', resetForm)
                    ])
                ]);
            }

            return () => {
                if (!web.value) {
                    return h('div', [
                        h('h2', 'Users'),
                        card(null, [h('p', { class: 'hint' },
                            'The command-line interface has no users. Nothing to set here.')])
                    ]);
                }
                return h('div', [
                    h('h2', 'Users'),
                    oidc.value ? card(null, [notice('info',
                        'Auth mode is OIDC: users sign in with their identity provider, and jllm creates them then. '
                        + 'Users listed here can have their role and expiry changed.')]) : null,
                    listCard(),
                    !oidc.value && !users.value.some((u) => u.role === 'admin')
                        ? notice('warn', authMode.value === 'both'
                            ? 'No user has the role admin: only an OIDC sign-in mapped to admin could administer jllm.'
                            : 'Add a user with the role admin: apply refuses a setup where nobody can sign in as administrator.')
                        : null,
                    formCard(),
                    notice('error', error.value),
                    notice('ok', message.value)
                ]);
            };
        }
    });
})();

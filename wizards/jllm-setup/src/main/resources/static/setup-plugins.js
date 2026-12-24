(function () {
    'use strict';

    const { h, defineComponent, reactive, ref, onMounted, onActivated } = Vue;
    const S = window.JllmSetup;
    const { field, pathField, select, checkbox, button, notice, card, actions } = S.ui;

    /** The text shown for a value of a plugin setting; '' for none. */
    function toText(type, value) {
        if (value == null) {
            return '';
        }
        if (type === 'STRING_LIST' && Array.isArray(value)) {
            return value.join('\n');
        }
        if (type === 'STRING_MAP' && typeof value === 'object') {
            return Object.keys(value).map((name) => name + '=' + value[name]).join('\n');
        }
        return typeof value === 'string' ? value : JSON.stringify(value);
    }

    /** The value of a typed text, null when it is empty. The server checks it. */
    function toValue(type, text) {
        if (text.trim() === '') {
            return null;
        }
        if (type === 'INT' || type === 'NUMBER') {
            const number = Number(text);
            return Number.isFinite(number) ? number : text;
        }
        if (type === 'BOOL') {
            return text === 'true' ? true : text === 'false' ? false : text;
        }
        if (type === 'STRING_LIST') {
            return text.split('\n').map((line) => line.trim()).filter((line) => line);
        }
        if (type === 'STRING_MAP') {
            const out = {};
            text.split('\n').filter((line) => line.trim()).forEach((line) => {
                const at = line.indexOf('=');
                if (at < 1) {
                    throw new Error('"' + line.trim() + '" is not name=value');
                }
                out[line.slice(0, at).trim()] = line.slice(at + 1).trim();
            });
            return out;
        }
        return text.trim();
    }

    function fieldHint(f) {
        const parts = [];
        if (f.help) {
            parts.push(/[.!?:]$/.test(f.help) ? f.help : f.help + '.');
        }
        if (f.type === 'SECRET_REF' && !(f.help || '').includes('env:')) {
            parts.push('env:NAME, never the secret itself.');
        } else if (f.type === 'SIZE') {
            parts.push('Bytes, or a size such as 256MB.');
        } else if (f.type === 'STRING_LIST') {
            parts.push('One per line.');
        } else if (f.type === 'STRING_MAP') {
            parts.push('One name=value per line.');
        }
        if (f.type !== 'SIZE' && (f.min != null || f.max != null)) {
            parts.push(f.min == null ? 'At most ' + f.max + '.' : f.max == null ? 'At least ' + f.min + '.'
                : 'From ' + f.min + ' to ' + f.max + '.');
        }
        if (f.levels.length > 1) {
            parts.push('jllm-web can also set it ' + [
                f.levels.includes('ROLE') ? 'per role' : null, f.levels.includes('USER') ? 'per user' : null
            ].filter(Boolean).join(' and ') + '.');
        }
        return parts.join(' ');
    }

    S.components.plugins = defineComponent({
        setup() {
            const pluginDir = ref('');
            const enabled = ref({});
            const skills = ref([]);
            const installed = ref(null);
            const warnings = ref([]);
            const error = ref('');
            const message = ref('');
            const scanning = ref(false);
            const publicUrl = reactive({ text: '', ofSignIn: false, web: true });
            /** Texts typed and not saved, by '<plugin>/<key>': a refused one stays on screen. */
            const typed = reactive({});
            /** Changes when a save is refused, so a checkbox goes back to the saved state. */
            const refused = ref(0);
            const skillForm = reactive({ name: '', description: '', path: '' });

            function show(data) {
                pluginDir.value = data.pluginDir || '';
                publicUrl.text = data.publicUrl || '';
                publicUrl.ofSignIn = !!data.publicUrlOfSignIn;
                publicUrl.web = data.web !== false;
                enabled.value = data.plugins || {};
                skills.value = data.skills || [];
                const count = Object.keys(enabled.value).filter((id) => enabled.value[id].enabled).length;
                S.setStatus('plugins', count > 0 || skills.value.length > 0 ? 'done' : 'pending');
            }

            async function load() {
                try {
                    show(await S.api('GET', '/api/groups/plugins'));
                } catch (e) {
                    error.value = e.message;
                }
            }

            /** Saves the folder, the skills and what is given: the server keeps everything else as it is. */
            async function save(change) {
                error.value = '';
                message.value = '';
                try {
                    show(await S.api('PUT', '/api/groups/plugins', Object.assign({
                        pluginDir: pluginDir.value || null,
                        skills: skills.value
                    }, change)));
                    return true;
                } catch (e) {
                    error.value = e.message;
                    refused.value++;
                    S.setStatus('plugins', 'warn');
                    return false;
                }
            }

            async function scan() {
                error.value = '';
                message.value = '';
                scanning.value = true;
                try {
                    const result = await S.api('POST', '/api/plugins/scan', { directory: pluginDir.value });
                    installed.value = result.plugins || [];
                    warnings.value = result.warnings || [];
                } catch (e) {
                    installed.value = null;
                    warnings.value = [];
                    error.value = e.message;
                } finally {
                    scanning.value = false;
                }
            }

            async function toggle(id, on) {
                await save({ plugins: { [id]: { enabled: on } } });
            }

            /** Saves one setting; null resets it. */
            async function setValue(id, f, value) {
                const entry = enabled.value[id] || {};
                if (await save({ plugins: { [id]: { enabled: !!entry.enabled, settings: { [f.key]: value } } } })) {
                    delete typed[id + '/' + f.key];
                }
            }

            async function setText(id, f, text) {
                typed[id + '/' + f.key] = text;
                let value;
                try {
                    value = toValue(f.type, text);
                } catch (e) {
                    error.value = f.label + ': ' + e.message;
                    return;
                }
                await setValue(id, f, value);
            }

            async function addSkill() {
                const next = skills.value.concat([{
                    name: skillForm.name.trim(),
                    description: skillForm.description.trim() || undefined,
                    path: skillForm.path.trim()
                }]);
                if (await save({ skills: next })) {
                    Object.assign(skillForm, { name: '', description: '', path: '' });
                    message.value = 'Skill added';
                }
            }

            async function removeSkill(index) {
                await save({ skills: skills.value.filter((_, i) => i !== index) });
            }

            onMounted(load);
            onActivated(load);

            /** The plugins of the scanned folder, then those of the draft that are not in it. */
            function pluginRows() {
                const found = (installed.value || []).map((p) => Object.assign({ present: true }, p));
                const others = Object.keys(enabled.value).filter((id) => !found.some((p) => p.id === id));
                return found.concat(others.map((id) => ({ id, present: false })));
            }

            function settingInput(id, f) {
                const settings = (enabled.value[id] || {}).settings || {};
                const stored = Object.prototype.hasOwnProperty.call(settings, f.key);
                const at = id + '/' + f.key;
                const text = typed[at] !== undefined ? typed[at] : toText(f.type, settings[f.key]);
                const standard = toText(f.type, f.default);
                const opts = { hint: fieldHint(f), help: 'plugin-setting', placeholder: standard };
                let input;
                if (f.type === 'BOOL' || f.type === 'ENUM') {
                    const values = f.type === 'BOOL' ? [['true', 'Yes'], ['false', 'No']] : f.options.map((o) => [o, o]);
                    const shown = values.find(([v]) => v === standard);
                    input = select(f.label, text, [['', shown ? 'Default (' + shown[1] + ')' : 'Not set']].concat(values),
                        (v) => setText(id, f, v), opts);
                } else {
                    opts.multiline = f.type === 'STRING_LIST' || f.type === 'STRING_MAP';
                    opts.onChange = (v) => setText(id, f, v);
                    input = field(f.label, text, (v) => { typed[at] = v; }, opts);
                }
                return h('div', { key: f.key }, [
                    input,
                    stored || typed[at] !== undefined ? button('Reset', () => setValue(id, f, null)) : null
                ]);
            }

            /** The global settings of an enabled plugin; null when it has none. */
            function settingsCard(plugin) {
                const fields = (plugin.fields || []).filter((f) => f.levels.includes('GLOBAL'));
                if (fields.length === 0 || !(enabled.value[plugin.id] || {}).enabled) {
                    return null;
                }
                return card('Settings of ' + plugin.id, [
                    h('p', { class: 'hint' }, 'An empty field keeps the default. Values per role and per user are set in '
                        + 'jllm-web.'),
                    h('div', { class: 'grid' }, fields.map((f) => settingInput(plugin.id, f)))
                ]);
            }

            function connectionText(c) {
                return c.label + (c.perUser ? ' (each user connects after signing in)' : ' (one login, by the administrator)');
            }

            function publicUrlCard() {
                const redirects = (installed.value || []).some((p) =>
                    (p.connections || []).some((c) => c.perUser && c.kind === 'OAUTH'));
                if (!publicUrl.web || (!redirects && !publicUrl.text)) {
                    return null;
                }
                return card('Public address', [
                    field('Public URL of jllm', publicUrl.text, (v) => { publicUrl.text = v; }, {
                        wide: true, placeholder: 'https://jllm.example.com', disabled: publicUrl.ofSignIn,
                        onChange: () => save({ publicUrl: publicUrl.text }),
                        hint: publicUrl.ofSignIn ? 'Set with the sign-in, in the step Start.'
                            : 'A plugin that logs users in through a browser redirect needs it. It goes into the run command.'
                    })
                ]);
            }

            return () => {
                const rows = pluginRows();
                return h('div', [
                    h('h2', 'Plugin list'),
                    card('Plugin folder', [
                        pathField('Folder with plugin jars', pluginDir.value, (v) => { pluginDir.value = v; },
                            {
                                placeholder: '/path/to/plugins',
                                onChange: () => save({}),
                                hint: 'Only plugins already installed in this folder are listed. Nothing is downloaded. '
                                    + 'The run command passes this folder to jllm.'
                            }),
                        actions([
                            button(scanning.value ? 'Scanning…' : 'Scan folder', scan,
                                { disabled: !pluginDir.value.trim() || scanning.value })
                        ])
                    ]),
                    card('Plugins', [
                        rows.length === 0
                            ? h('p', { class: 'hint' }, installed.value
                                ? 'No plugins found in this folder.'
                                : 'Scan the folder to list the installed plugins.')
                            : h('ul', { class: 'rows' }, rows.map((row) => h('li', { key: row.id }, [
                                h('div', [
                                    h('strong', row.id),
                                    row.description ? h('div', { class: 'meta' }, row.description) : null,
                                    (row.connections || []).length
                                        ? h('div', { class: 'meta' }, 'Connections: ' + row.connections.map(connectionText).join(', '))
                                        : null,
                                    row.jar ? h('div', { class: 'meta mono' }, row.jar) : null,
                                    row.present ? null : h('div', { class: 'meta' },
                                        installed.value ? 'saved, not in this folder' : 'saved, not scanned')
                                ]),
                                h('div', { key: 'enabled' + refused.value }, [
                                    checkbox('Enabled', enabled.value[row.id] ? enabled.value[row.id].enabled : false,
                                        (on) => toggle(row.id, on))
                                ])
                            ]))),
                        warnings.value.length
                            ? h('ul', { class: 'hint' }, warnings.value.map((w) => h('li', w)))
                            : null
                    ]),
                    publicUrlCard(),
                    (installed.value || []).map(settingsCard),
                    notice('error', error.value),
                    card('Global skills', [
                        skills.value.length === 0
                            ? h('p', { class: 'hint' }, 'No global skills. Skills here apply to every role.')
                            : h('ul', { class: 'rows' }, skills.value.map((skill, index) => h('li', { key: skill.name + index }, [
                                h('div', [
                                    h('strong', skill.name),
                                    skill.description ? h('div', { class: 'meta' }, skill.description) : null,
                                    h('div', { class: 'meta mono' }, skill.path)
                                ]),
                                button('Remove', () => removeSkill(index), { danger: true })
                            ]))),
                        h('div', { class: 'grid' }, [
                            field('Name', skillForm.name, (v) => { skillForm.name = v; }, { placeholder: 'review' }),
                            field('Description', skillForm.description, (v) => { skillForm.description = v; }),
                            pathField('Skill file', skillForm.path, (v) => { skillForm.path = v; }, {
                                files: true, suffix: '.md', placeholder: '/path/to/skill/SKILL.md',
                                hint: 'The skill\'s markdown file. The command line reads it at run time; for the web '
                                    + 'interface apply copies it into the web skill store (name: a-z, 0-9, _ or -).'
                            })
                        ]),
                        actions([
                            button('Add skill', addSkill, {
                                primary: true,
                                disabled: !skillForm.name.trim() || !skillForm.path.trim()
                            })
                        ])
                    ]),
                    notice('ok', message.value)
                ]);
            };
        }
    });
})();

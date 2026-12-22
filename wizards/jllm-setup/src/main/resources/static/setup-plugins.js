(function () {
    'use strict';

    const { h, defineComponent, reactive, ref, onMounted, onActivated } = Vue;
    const S = window.JllmSetup;
    const { field, pathField, checkbox, button, notice, card, actions } = S.ui;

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
            const skillForm = reactive({ name: '', description: '', path: '' });

            function show(data) {
                pluginDir.value = data.pluginDir || '';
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

            async function save(next) {
                error.value = '';
                message.value = '';
                try {
                    show(await S.api('PUT', '/api/groups/plugins', {
                        pluginDir: pluginDir.value || null,
                        plugins: next.plugins,
                        skills: next.skills
                    }));
                    return true;
                } catch (e) {
                    error.value = e.message;
                    S.setStatus('plugins', 'warn');
                    return false;
                }
            }

            function currentBody() {
                return { plugins: enabled.value, skills: skills.value };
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
                const plugins = Object.assign({}, enabled.value, { [id]: { enabled: on } });
                await save({ plugins, skills: skills.value });
            }

            async function addSkill() {
                const next = skills.value.concat([{
                    name: skillForm.name.trim(),
                    description: skillForm.description.trim() || undefined,
                    path: skillForm.path.trim()
                }]);
                if (await save({ plugins: enabled.value, skills: next })) {
                    Object.assign(skillForm, { name: '', description: '', path: '' });
                    message.value = 'Skill added';
                }
            }

            async function removeSkill(index) {
                await save({ plugins: enabled.value, skills: skills.value.filter((_, i) => i !== index) });
            }

            onMounted(load);
            onActivated(load);

            function pluginRows() {
                if (installed.value) {
                    return installed.value.map((p) => ({ id: p.id, jar: p.jar, present: true }));
                }
                return Object.keys(enabled.value).map((id) => ({ id, jar: null, present: null }));
            }

            return () => {
                const rows = pluginRows();
                return h('div', [
                    h('h2', 'Plugin list'),
                    card('Plugin folder', [
                        pathField('Folder with plugin jars', pluginDir.value, (v) => { pluginDir.value = v; },
                            {
                                placeholder: '/path/to/plugins',
                                onChange: () => save(currentBody()),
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
                                    row.jar ? h('div', { class: 'meta mono' }, row.jar) : null,
                                    row.present === null ? h('div', { class: 'meta' }, 'saved, not scanned') : null
                                ]),
                                checkbox('Enabled', enabled.value[row.id] ? enabled.value[row.id].enabled : false,
                                    (on) => toggle(row.id, on))
                            ]))),
                        warnings.value.length
                            ? h('ul', { class: 'hint' }, warnings.value.map((w) => h('li', w)))
                            : null
                    ]),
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
                    notice('error', error.value),
                    notice('ok', message.value)
                ]);
            };
        }
    });
})();

(function () {
    'use strict';

    const { h, defineComponent, ref, reactive, onMounted } = Vue;
    const S = (window.JllmSetup = window.JllmSetup || {});
    S.components = S.components || {};

    S.components.run = defineComponent({
        setup() {
            const commands = ref([]);
            const error = ref('');
            const copied = ref('');
            const opts = reactive({ port: '', smallModel: false, trustProject: false });
            const isCli = ref(false);
            const hasWeb = ref(false);

            async function load() {
                error.value = '';
                try {
                    const port = String(opts.port).trim();
                    const data = await S.api('POST', '/api/run', {
                        port: port === '' ? null : Number(port),
                        smallModel: opts.smallModel,
                        trustProject: opts.trustProject
                    });
                    isCli.value = (data.commands || []).some((c) => c.solution === 'cli');
                    hasWeb.value = (data.commands || []).some((c) => c.solution === 'web');
                    commands.value = data.commands || [];
                    S.setStatus('run', commands.value.length > 0 ? 'done' : 'pending');
                } catch (e) {
                    error.value = e.message;
                    S.setStatus('run', 'warn');
                }
            }

            async function copy(entry) {
                try {
                    await navigator.clipboard.writeText(entry.command);
                    copied.value = entry.solution;
                } catch (e) {
                    error.value = 'Copy failed. Select the command text and copy it by hand.';
                }
            }

            function download(entry, kind) {
                const url = URL.createObjectURL(new Blob([entry.scripts[kind]], { type: 'text/plain' }));
                const a = document.createElement('a');
                a.href = url;
                a.download = 'start-jllm-' + entry.solution + '.' + kind;
                document.body.appendChild(a);
                a.click();
                a.remove();
                URL.revokeObjectURL(url);
            }

            onMounted(load);

            return () => h('div', [
                h('h2', 'Run command'),
                S.status.review === 'done' ? null : S.ui.notice('warn', 'Nothing has been written yet. The settings '
                    + 'are only a draft until you press Apply in step 7 (Review and apply); jllm would start with the '
                    + 'previous settings.'),
                h('p', { class: 'hint' }, 'Start jllm from a terminal with this command. The wizard does not start it for you.'),
                hasWeb.value ? S.ui.field('Web port', opts.port, (v) => { opts.port = v; }, {
                    type: 'number', placeholder: '8080', onChange: load, hint: 'Blank keeps the default.'
                }) : null,
                isCli.value ? S.ui.checkbox('Small model (--small-model)', opts.smallModel, (v) => { opts.smallModel = v; load(); }) : null,
                isCli.value ? S.ui.checkbox('Trust project (--trust-project)', opts.trustProject, (v) => { opts.trustProject = v; load(); }) : null,
                commands.value.map((entry) => h('section', { class: 'card', key: entry.solution }, [
                    h('h3', entry.solution === 'web' ? 'Web interface' : 'Command-line interface'),
                    h('pre', { class: 'command' }, entry.command),
                    S.ui.actions([S.ui.button('Copy command', () => copy(entry), { primary: true }), S.ui.button('Download .sh', () => download(entry, 'sh')), S.ui.button('Download .bat', () => download(entry, 'bat')), S.ui.button('Download .ps1', () => download(entry, 'ps1'))]),
                    entry.notes && entry.notes.length
                        ? h('ul', { class: 'hint' }, entry.notes.map((note) => h('li', note)))
                        : null,
                    copied.value === entry.solution ? S.ui.notice('ok', 'Copied.') : null
                ])),
                S.ui.notice('error', error.value)
            ]);
        }
    });
})();

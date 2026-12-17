(function () {
    'use strict';

    const { h, defineComponent, ref, onMounted } = Vue;
    const S = (window.JllmSetup = window.JllmSetup || {});
    S.components = S.components || {};

    S.components.run = defineComponent({
        setup() {
            const commands = ref([]);
            const error = ref('');
            const copied = ref('');

            async function load() {
                error.value = '';
                try {
                    const data = await S.api('GET', '/api/run');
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

            onMounted(load);

            return () => h('div', [
                h('h2', 'Run command'),
                h('p', { class: 'hint' }, 'Start jllm from a terminal with this command. The wizard does not start it for you.'),
                commands.value.map((entry) => h('section', { class: 'card', key: entry.solution }, [
                    h('h3', entry.solution === 'web' ? 'Web interface' : 'Command-line interface'),
                    h('pre', { class: 'command' }, entry.command),
                    S.ui.actions([S.ui.button('Copy command', () => copy(entry), { primary: true })]),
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

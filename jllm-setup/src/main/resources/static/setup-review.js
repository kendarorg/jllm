(function () {
    'use strict';

    const { h, defineComponent, reactive, ref, onMounted } = Vue;
    const S = (window.JllmSetup = window.JllmSetup || {});
    S.components = S.components || {};

    const SECTION_LABELS = { added: 'Added', changed: 'Changed', removed: 'Removed' };

    function diffRows(title, diff) {
        if (!diff) {
            return null;
        }
        const rows = Object.keys(SECTION_LABELS)
            .filter((key) => diff[key] && diff[key].length > 0)
            .map((key) => h('li', SECTION_LABELS[key] + ': ' + diff[key].join(', ')));
        return h('div', { class: 'diff-block' }, [
            h('h4', title),
            rows.length ? h('ul', rows) : h('p', { class: 'hint' }, 'No change.')
        ]);
    }

    S.components.review = defineComponent({
        setup() {
            const review = ref(null);
            const error = ref('');
            const message = ref('');
            const busy = ref(false);
            const confirmed = reactive({});
            const sqlConnection = reactive({ jdbcUrl: '', user: '', password: '' });

            function show(data) {
                review.value = data;
                const warnings = data.warnings || [];
                warnings.forEach((w) => {
                    if (!(w.id in confirmed)) {
                        confirmed[w.id] = false;
                    }
                });
                const ready = warnings.every((w) => confirmed[w.id]);
                S.setStatus('review', warnings.length === 0 || ready ? 'pending' : 'warn');
            }

            async function load() {
                error.value = '';
                try {
                    show(await S.api('GET', '/api/review'));
                } catch (e) {
                    error.value = e.message;
                }
            }

            const isSql = () => review.value && review.value.target && review.value.target.kind === 'sql';

            const allConfirmed = () => {
                const warnings = (review.value && review.value.warnings) || [];
                return warnings.every((w) => confirmed[w.id]);
            };

            async function apply() {
                error.value = '';
                message.value = '';
                busy.value = true;
                const body = { confirmed: Object.keys(confirmed).filter((id) => confirmed[id]) };
                if (isSql()) {
                    body.jdbcUrl = sqlConnection.jdbcUrl;
                    body.user = sqlConnection.user;
                    body.password = sqlConnection.password;
                }
                try {
                    const result = await S.api('POST', '/api/review/apply', body);
                    sqlConnection.password = '';
                    message.value = 'Applied to ' + result.target + '.'
                        + (result.backup ? ' The previous files are in ' + result.backup + '.' : '');
                    await load();
                    S.setStatus('review', 'done');
                } catch (e) {
                    error.value = e.message;
                    S.setStatus('review', 'warn');
                } finally {
                    busy.value = false;
                }
            }

            function diffCard() {
                const data = review.value;
                if (!data) {
                    return null;
                }
                if (!data.diffAvailable) {
                    return h('section', { class: 'card' }, [
                        h('h3', 'Changes'),
                        h('p', { class: 'hint' }, 'The SQL store is not compared before apply. Apply replaces the stored settings, roles and users that the draft has.')
                    ]);
                }
                return h('section', { class: 'card' }, [
                    h('h3', 'Changes against ' + data.target.description),
                    diffRows('Settings sections', data.sections),
                    diffRows('Roles', data.roles),
                    diffRows('Users', data.users)
                ]);
            }

            function warningsCard() {
                const warnings = (review.value && review.value.warnings) || [];
                if (warnings.length === 0) {
                    return h('section', { class: 'card' }, [
                        h('h3', 'Weaker settings'),
                        h('p', { class: 'hint' }, 'None. Every setting matches the chosen security level.')
                    ]);
                }
                return h('section', { class: 'card' }, [
                    h('h3', 'Weaker settings'),
                    h('p', { class: 'hint' }, 'Some settings are less strict than the security level you chose. '
                        + 'To apply anyway, tick the box next to each one below. Apply stays disabled until all are ticked.'),
                    h('ul', { class: 'warnings' }, warnings.map((w) => h('li', [
                        S.ui.checkbox(w.message, !!confirmed[w.id], (value) => { confirmed[w.id] = value; }, { wide: true })
                    ])))
                ]);
            }

            function sqlCard() {
                if (!isSql()) {
                    return null;
                }
                return h('section', { class: 'card' }, [
                    h('h3', 'SQL connection'),
                    h('p', { class: 'hint' }, 'Used once for this apply. It is not stored in the draft or in any file.'),
                    S.ui.field('JDBC URL', sqlConnection.jdbcUrl, (v) => { sqlConnection.jdbcUrl = v; }, { wide: true }),
                    S.ui.field('User', sqlConnection.user, (v) => { sqlConnection.user = v; }),
                    S.ui.field('Password', sqlConnection.password, (v) => { sqlConnection.password = v; }, { type: 'password' })
                ]);
            }

            onMounted(load);

            return () => h('div', [
                h('h2', 'Review and apply'),
                review.value ? h('p', { class: 'hint' }, 'Target: ' + review.value.target.description) : null,
                diffCard(),
                warningsCard(),
                sqlCard(),
                S.ui.actions([
                    S.ui.button('Apply', apply, { primary: true, disabled: busy.value || !review.value || !allConfirmed() }),
                    S.ui.button('Refresh', load, { disabled: busy.value })
                ]),
                review.value && !allConfirmed()
                    ? S.ui.notice('warn', 'Apply is disabled: tick every box under "Weaker settings" above.') : null,
                S.ui.notice('error', error.value),
                S.ui.notice('ok', message.value)
            ]);
        }
    });
})();

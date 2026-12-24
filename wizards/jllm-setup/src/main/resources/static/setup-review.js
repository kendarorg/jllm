(function () {
    'use strict';

    const { h, defineComponent, reactive, ref, onMounted, onActivated } = Vue;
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
                S.setStatus('review', data.applied ? 'done' : (warnings.length === 0 || ready ? 'pending' : 'warn'));
            }

            const isSql = () => review.value && review.value.target && review.value.target.kind === 'sql';

            function sqlBody() {
                return { jdbcUrl: sqlConnection.jdbcUrl, user: sqlConnection.user, password: sqlConnection.password };
            }

            async function load() {
                error.value = '';
                try {
                    show(await S.api('GET', '/api/review'));
                } catch (e) {
                    error.value = e.message;
                }
            }

            async function compare() {
                error.value = '';
                busy.value = true;
                try {
                    show(await S.api('POST', '/api/review', sqlBody()));
                } catch (e) {
                    error.value = e.message;
                } finally {
                    busy.value = false;
                }
            }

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
                    Object.assign(body, sqlBody());
                }
                try {
                    const result = await S.api('POST', '/api/review/apply', body);
                    message.value = 'Applied to ' + result.target + '.'
                        + (result.backup ? ' The previous content is in ' + result.backup + '.' : '');
                    if (isSql()) {
                        show(await S.api('POST', '/api/review', sqlBody()));
                    } else {
                        await load();
                    }
                    sqlConnection.password = '';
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
                        h('p', { class: 'hint' }, 'Give the SQL connection below and press Compare to see what apply '
                            + 'changes. Apply makes the database hold exactly the draft\'s settings, roles and users: '
                            + 'what the draft does not have is removed. Global skills are added.')
                    ]);
                }
                return h('section', { class: 'card' }, [
                    h('h3', 'Changes against ' + data.target.description),
                    diffRows('Settings sections', data.sections),
                    diffRows('Roles', data.roles),
                    diffRows('Users', data.users),
                    data.skills ? diffRows('Global skills', data.skills) : null
                ]);
            }

            function notesCard() {
                const notes = (review.value && review.value.notes) || [];
                return notes.length ? h('section', { class: 'card' }, [
                    h('h3', 'Notes'),
                    h('ul', { class: 'hint' }, notes.map((note) => h('li', note)))
                ]) : null;
            }

            function warningsCard() {
                const warnings = (review.value && review.value.warnings) || [];
                if (warnings.length === 0) {
                    return h('section', { class: 'card' }, [
                        h('h3', 'To confirm'),
                        h('p', { class: 'hint' }, 'Nothing. Every setting matches the chosen security level.')
                    ]);
                }
                return h('section', { class: 'card' }, [
                    h('h3', 'To confirm'),
                    h('p', { class: 'hint' }, 'These settings are weaker than the security level you chose, apply writes '
                        + 'them differently from the draft, or they need something from you before the start. To apply anyway, tick each one.'),
                    h('ul', { class: 'warnings' }, warnings.map((w) => h('li', { key: w.id }, [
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
                    h('p', { class: 'hint' }, 'Used for Compare and Apply. User and password are not stored; the JDBC '
                        + 'URL, without any password parameter, is kept for the run command after apply.'),
                    S.ui.field('JDBC URL', sqlConnection.jdbcUrl, (v) => { sqlConnection.jdbcUrl = v; },
                        { wide: true, placeholder: 'jdbc:postgresql://host:5432/jllm' }),
                    S.ui.field('User', sqlConnection.user, (v) => { sqlConnection.user = v; }),
                    S.ui.field('Password', sqlConnection.password, (v) => { sqlConnection.password = v; }, { type: 'password' }),
                    S.ui.actions([S.ui.button('Compare', compare, { disabled: busy.value || !sqlConnection.jdbcUrl.trim() })])
                ]);
            }

            onMounted(load);
            onActivated(load);

            return () => h('div', [
                h('h2', 'Review and apply'),
                review.value ? h('p', { class: 'hint' }, 'Target: ' + review.value.target.description
                    + (review.value.applied ? ' · the draft as it is now is applied' : '')) : null,
                sqlCard(),
                diffCard(),
                notesCard(),
                warningsCard(),
                S.ui.actions([
                    S.ui.button('Apply', apply, { primary: true, disabled: busy.value || !review.value || !allConfirmed()
                        || (isSql() && !sqlConnection.jdbcUrl.trim()) }),
                    S.ui.button('Refresh', isSql() && sqlConnection.jdbcUrl.trim() ? compare : load, { disabled: busy.value })
                ]),
                review.value && !allConfirmed()
                    ? S.ui.notice('warn', 'Apply is disabled: tick every box under "To confirm" above.') : null,
                S.ui.notice('error', error.value),
                S.ui.notice('ok', message.value)
            ]);
        }
    });
})();

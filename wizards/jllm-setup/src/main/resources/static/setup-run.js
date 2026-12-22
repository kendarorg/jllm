(function () {
    'use strict';

    const { h, defineComponent, ref, reactive, onMounted, onActivated } = Vue;
    const S = (window.JllmSetup = window.JllmSetup || {});
    S.components = S.components || {};

    S.components.run = defineComponent({
        setup() {
            const commands = ref([]);
            const error = ref('');
            const copied = ref('');
            const applied = ref(false);
            const opts = reactive({ port: '', smallModel: false, trustProject: false });
            const jars = reactive({ web: '', cli: '' });
            const isCli = ref(false);
            const hasWeb = ref(false);
            const setupFile = ref('');

            /**
             * Without arguments: the command with the options saved in setup.json (shown in the fields).
             * With 'save' or 'web' / 'cli': saves the fields (and that jar path) as the last options.
             */
            async function load(jar) {
                error.value = '';
                try {
                    let data;
                    if (jar === undefined) {
                        data = await S.api('GET', '/api/run');
                        const saved = data.options || {};
                        opts.port = saved.port == null ? '' : String(saved.port);
                        opts.smallModel = !!saved.smallModel;
                        opts.trustProject = !!saved.trustProject;
                    } else {
                        const port = String(opts.port).trim();
                        const body = {
                            port: port === '' ? null : Number(port),
                            smallModel: opts.smallModel,
                            trustProject: opts.trustProject
                        };
                        if (jar === 'web') {
                            body.webJar = jars.web;
                        } else if (jar === 'cli') {
                            body.cliJar = jars.cli;
                        }
                        data = await S.api('POST', '/api/run', body);
                    }
                    isCli.value = (data.commands || []).some((c) => c.solution === 'cli');
                    hasWeb.value = (data.commands || []).some((c) => c.solution === 'web');
                    jars.web = data.webJar || '';
                    jars.cli = data.cliJar || '';
                    applied.value = !!data.applied;
                    commands.value = data.commands || [];
                    setupFile.value = data.setupFile || '';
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

            const dialect = ref('sqlite');
            const bundling = ref(false);

            async function bundle() {
                error.value = '';
                bundling.value = true;
                try {
                    const data = await S.api('POST', '/api/run/bundle', { dialect: dialect.value });
                    const raw = atob(data.base64);
                    const bytes = new Uint8Array(raw.length);
                    for (let i = 0; i < raw.length; i++) {
                        bytes[i] = raw.charCodeAt(i);
                    }
                    const url = URL.createObjectURL(new Blob([bytes], { type: 'application/zip' }));
                    const a = document.createElement('a');
                    a.href = url;
                    a.download = data.name;
                    document.body.appendChild(a);
                    a.click();
                    a.remove();
                    URL.revokeObjectURL(url);
                } catch (e) {
                    error.value = e.message;
                } finally {
                    bundling.value = false;
                }
            }

            const docker = reactive({ dialect: 'postgres', socket: false, nodes: '1', busy: false, path: '', opened: false, notes: [] });

            async function dockerBundle() {
                error.value = '';
                docker.busy = true;
                docker.path = '';
                try {
                    const data = await S.api('POST', '/api/run/docker',
                        { dialect: docker.dialect, dockerSocket: docker.socket, nodes: Number(String(docker.nodes).trim() || '1') });
                    docker.path = data.path || '';
                    docker.opened = !!data.opened;
                    docker.notes = data.notes || [];
                } catch (e) {
                    error.value = e.message;
                } finally {
                    docker.busy = false;
                }
            }

            function dockerCard() {
                if (!hasWeb.value) {
                    return null;
                }
                return S.ui.card('Docker Compose bundle', [
                    h('p', { class: 'hint' }, 'A zip that builds and starts this jllm-web with Docker Compose: the jllm-web '
                        + 'jar with its lib-ext and the plugin folder, a Dockerfile, the database filled with this draft, '
                        + 'a Caddy TLS proxy and a .env with generated secrets. It is written into the draft folder and '
                        + 'shown in the file manager. Unzip it, check .env, then run: docker compose up -d --build'),
                    S.ui.select('Database', docker.dialect,
                        [['postgres', 'PostgreSQL'], ['mysql', 'MySQL 8.4'], ['sqlite', 'SQLite (on the data volume)']],
                        (v) => { docker.dialect = v; }),
                    S.ui.field('Web nodes', docker.nodes, (v) => { docker.nodes = v; }, {
                        type: 'number', placeholder: '1',
                        hint: '1: one jllm-web. 2 to 8: that many nodes behind the proxy, with Redis (cluster) and '
                            + 'MinIO (workspace snapshot store of the Docker sandboxes); PostgreSQL or MySQL only.'
                    }),
                    S.ui.checkbox('Mount the host Docker socket (roles on a Docker sandbox; use rootless Docker)',
                        docker.socket, (v) => { docker.socket = v; }),
                    S.ui.actions([S.ui.button('Write Docker zip', dockerBundle, { disabled: docker.busy })]),
                    docker.path ? S.ui.notice('ok', 'Written: ' + docker.path
                        + (docker.opened ? '' : ' (the file manager could not be opened)')) : null,
                    docker.path && docker.notes.length
                        ? h('ul', { class: 'hint' }, docker.notes.map((note) => h('li', note)))
                        : null
                ]);
            }

            function bundleCard() {
                if (hasWeb.value) {
                    return S.ui.card('Download for a SQL store', [
                        h('p', { class: 'hint' }, 'A zip with the SQL script that creates the jllm tables in an empty '
                            + 'database and fills them with this draft (settings, roles, users, global skills), and the '
                            + 'start scripts (.sh, .ps1) for jllm-web on that store. Set JLLM_SQL_URL, JLLM_SQL_USER and '
                            + 'JLLM_SQL_PASSWORD before starting. The script holds password hashes: keep it private.'),
                        S.ui.select('Database', dialect.value,
                            [['sqlite', 'SQLite'], ['mysql', 'MySQL 8+'], ['postgres', 'PostgreSQL']],
                            (v) => { dialect.value = v; }),
                        S.ui.actions([S.ui.button('Download zip', bundle, { disabled: bundling.value })])
                    ]);
                }
                if (isCli.value) {
                    return S.ui.card('Download', [
                        h('p', { class: 'hint' }, 'A zip with the settings.json of this draft and the start scripts '
                            + '(.sh, .ps1) that pass it to jllm-cli from the same folder.'),
                        S.ui.actions([S.ui.button('Download zip', bundle, { disabled: bundling.value })])
                    ]);
                }
                return null;
            }

            onMounted(() => load());
            onActivated(() => load());

            return () => h('div', [
                h('h2', 'Run command'),
                applied.value ? null : S.ui.notice('warn', 'The draft as it is now has not been applied. The settings '
                    + 'are only a draft until you press Apply in step 7 (Review and apply); jllm would start with the '
                    + 'previous settings.'),
                h('p', { class: 'hint' }, 'Start jllm from a terminal with this command. The wizard does not start it for you.'),
                setupFile.value ? h('p', { class: 'hint' }, 'Jars, options and the other wizard choices are kept in ' + setupFile.value + '.') : null,
                hasWeb.value ? S.ui.pathField('jllm-web jar', jars.web, (v) => { jars.web = v; }, {
                    files: true, suffix: '.jar', placeholder: '/path/to/jllm-web.jar', onChange: () => load('web'),
                    hint: 'The jar on the machine where jllm runs. Pick it, or type the path by hand.'
                }) : null,
                isCli.value ? S.ui.pathField('jllm-cli jar', jars.cli, (v) => { jars.cli = v; }, {
                    files: true, suffix: '.jar', placeholder: '/path/to/jllm-cli.jar', onChange: () => load('cli'),
                    hint: 'The jar on the machine where jllm runs. Pick it, or type the path by hand.'
                }) : null,
                hasWeb.value ? S.ui.field('Web port', opts.port, (v) => { opts.port = v; }, {
                    type: 'number', placeholder: '8080', onChange: () => load('save'), hint: 'Blank keeps the default.'
                }) : null,
                isCli.value ? S.ui.checkbox('Small model (--small-model)', opts.smallModel, (v) => { opts.smallModel = v; load('save').catch(e => { error.value = e.message; }); }) : null,
                isCli.value ? S.ui.checkbox('Trust project (--trust-project)', opts.trustProject, (v) => { opts.trustProject = v; load('save').catch(e => { error.value = e.message; }); }) : null,
                commands.value.map((entry) => h('section', { class: 'card', key: entry.solution }, [
                    h('h3', entry.solution === 'web' ? 'Web interface' : 'Command-line interface'),
                    h('pre', { class: 'command' }, entry.command),
                    S.ui.actions([S.ui.button('Copy command', () => copy(entry), { primary: true }), S.ui.button('Download .sh', () => download(entry, 'sh')), S.ui.button('Download .bat', () => download(entry, 'bat')), S.ui.button('Download .ps1', () => download(entry, 'ps1'))]),
                    entry.notes && entry.notes.length
                        ? h('ul', { class: 'hint' }, entry.notes.map((note) => h('li', note)))
                        : null,
                    copied.value === entry.solution ? S.ui.notice('ok', 'Copied.') : null
                ])),
                bundleCard(),
                dockerCard(),
                S.ui.notice('error', error.value)
            ]);
        }
    });
})();

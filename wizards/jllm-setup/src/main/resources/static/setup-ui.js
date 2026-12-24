(function () {
    'use strict';

    const { h } = Vue;
    const S = (window.JllmSetup = window.JllmSetup || {});
    S.components = S.components || {};

    function field(label, value, onInput, opts) {
        const o = opts || {};
        const attrs = {
            value: value == null ? '' : value,
            placeholder: o.placeholder || '',
            disabled: !!o.disabled,
            onInput: (e) => onInput(e.target.value),
            autocomplete: 'off'
        };
        if (o.onChange) {
            attrs.onChange = (e) => o.onChange(e.target.value);
        }
        let control;
        if (o.multiline) {
            control = h('textarea', attrs);
        } else {
            attrs.type = o.type || 'text';
            control = h('input', attrs);
        }
        return h('label', { class: 'field' + (o.wide ? ' wide' : '') }, [
            h('span', { class: 'label' }, [label, S.help.button(label, o.help)]),
            o.hint ? h('span', { class: 'hint' }, o.hint) : null,
            control
        ]);
    }

    function select(label, value, options, onChange, opts) {
        const o = opts || {};
        return h('label', { class: 'field' + (o.wide ? ' wide' : '') }, [
            h('span', { class: 'label' }, [label, S.help.button(label, o.help)]),
            o.hint ? h('span', { class: 'hint' }, o.hint) : null,
            h('select', {
                value: value == null ? '' : value,
                disabled: !!o.disabled,
                onChange: (e) => onChange(e.target.value)
            }, options.map(([v, text]) => h('option', { value: v, key: v }, text)))
        ]);
    }

    function checkbox(label, checked, onChange, opts) {
        const o = opts || {};
        return h('label', { class: 'check' }, [
            h('input', {
                type: 'checkbox',
                checked: !!checked,
                disabled: !!o.disabled,
                onChange: (e) => onChange(e.target.checked)
            }),
            h('span', label),
            S.help.button(label, o.help),
            o.hint ? h('span', { class: 'hint' }, o.hint) : null
        ]);
    }

    function button(label, onClick, opts) {
        const o = opts || {};
        return h('button', {
            type: 'button',
            class: ['btn', o.primary ? 'primary' : '', o.danger ? 'danger' : ''].join(' ').trim(),
            disabled: !!o.disabled,
            onClick: () => onClick()
        }, label);
    }

    function notice(kind, text) {
        if (!text) {
            return null;
        }
        return h('p', { class: 'notice ' + kind, role: kind === 'error' ? 'alert' : 'status' }, text);
    }

    function card(title, children) {
        return h('section', { class: 'card' }, [title ? h('h3', title) : null].concat(children || []));
    }

    function actions(children) {
        return h('div', { class: 'actions' }, children);
    }

    /**
     * The folder/file browser behind the Browse buttons. The page cannot read local paths, so the server lists the
     * folders of the machine the setup runs on and the user picks one.
     */
    const picker = Vue.reactive({
        open: false, files: false, suffix: null, path: '', typed: '', parent: null,
        entries: [], roots: [], error: '', onPick: null
    });

    async function listFolder(path) {
        try {
            const data = await S.api('POST', '/api/fs/list', { path: path, files: picker.files, suffix: picker.suffix });
            picker.path = data.path;
            picker.typed = data.path;
            picker.parent = data.parent;
            picker.entries = data.entries || [];
            picker.roots = data.roots || [];
            picker.error = data.error || '';
        } catch (e) {
            picker.error = e.message;
        }
    }

    function browse(current, opts, onPick) {
        picker.open = true;
        picker.files = !!opts.files;
        picker.suffix = opts.suffix || null;
        picker.onPick = onPick;
        picker.error = '';
        listFolder(current || '').catch(e => { picker.error = e.message; });
    }

    function pick(path) {
        const done = picker.onPick;
        picker.open = false;
        picker.onPick = null;
        if (done) {
            done(path);
        }
    }

    /** The dialog of the Browse buttons; the app renders it once at its root. */
    function pickerDialog() {
        if (!picker.open) {
            return null;
        }
        return h('div', { class: 'picker-overlay', onClick: (e) => { if (e.target === e.currentTarget) { picker.open = false; } } }, [
            h('div', { class: 'picker', role: 'dialog' }, [
                h('h3', picker.files ? 'Choose a file' + (picker.suffix ? ' (' + picker.suffix + ')' : '') : 'Choose a folder'),
                h('div', { class: 'path-row' }, [
                    h('input', {
                        value: picker.typed,
                        onInput: (e) => { picker.typed = e.target.value; },
                        onKeydown: (e) => { if (e.key === 'Enter') { listFolder(picker.typed).catch(e => { picker.error = e.message; }); } }
                    }),
                    button('Go', () => listFolder(picker.typed)),
                    button('Up', () => listFolder(picker.parent), { disabled: !picker.parent }),
                    picker.roots.length > 1 ? h('select', {
                        value: '',
                        onChange: (e) => { if (e.target.value) { listFolder(e.target.value).catch(e => { picker.error = e.message; }); } }
                    }, [h('option', { value: '' }, 'Drive…')].concat(picker.roots.map((r) => h('option', { value: r, key: r }, r)))) : null
                ]),
                notice('error', picker.error),
                h('ul', { class: 'picker-list' }, picker.entries.length === 0
                    ? [h('li', { class: 'hint' }, picker.files ? 'No folders or matching files here.' : 'No folders here.')]
                    : picker.entries.map((entry) => h('li', {
                        key: entry.path,
                        class: entry.dir ? 'dir' : 'file',
                        title: entry.path,
                        onClick: () => (entry.dir ? listFolder(entry.path) : pick(entry.path))
                    }, entry.name))),
                actions([
                    picker.files ? null : button('Choose this folder', () => pick(picker.path), { primary: true }),
                    button('Cancel', () => { picker.open = false; })
                ])
            ])
        ]);
    }

    /**
     * A path typed by hand or picked with Browse. The path may not exist on this machine (jllm may run elsewhere).
     *
     * @param opts as {@link field}, plus {@code files} (pick a file, not a folder) and {@code suffix} (only such files)
     */
    function pathField(label, value, onInput, opts) {
        const o = opts || {};
        const attrs = {
            value: value == null ? '' : value,
            placeholder: o.placeholder || '',
            disabled: !!o.disabled,
            onInput: (e) => onInput(e.target.value),
            autocomplete: 'off',
            spellcheck: false
        };
        if (o.onChange) {
            attrs.onChange = (e) => o.onChange(e.target.value);
        }
        return h('label', { class: 'field' + (o.wide === false ? '' : ' wide') }, [
            h('span', { class: 'label' }, [label, S.help.button(label, o.help)]),
            o.hint ? h('span', { class: 'hint' }, o.hint) : null,
            h('div', { class: 'path-row' }, [
                h('input', attrs),
                button('Browse…', () => browse(value, o, (path) => {
                    onInput(path);
                    if (o.onChange) {
                        o.onChange(path);
                    }
                }), { disabled: !!o.disabled })
            ])
        ]);
    }

    S.ui = { field, pathField, select, checkbox, button, notice, card, actions, pickerDialog };
})();

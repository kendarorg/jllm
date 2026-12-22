(function () {
    'use strict';

    const { h, reactive } = Vue;
    const S = (window.JllmSetup = window.JllmSetup || {});

    /**
     * The help texts behind the (i) buttons. Texts are registered by key, from any script, with
     * {@code S.help.add({ 'scope.Label': 'text' })}; later registrations override earlier ones. A field looks up
     * {@code <scope>.<label>} (the scope is the step on screen), then {@code *.<label>}; or uses an explicit
     * {@code help} option (a key, or a text with a space in it).
     */
    const texts = {};
    const state = reactive({ open: false, title: '', text: '' });
    let scope = '';

    function add(map) {
        Object.assign(texts, map);
    }

    function lookup(label, explicit) {
        if (explicit) {
            return texts[explicit] || (explicit.indexOf(' ') >= 0 ? explicit : null);
        }
        return texts[scope + '.' + label] || texts['*.' + label] || null;
    }

    function show(title, text) {
        state.title = title;
        state.text = text;
        state.open = true;
    }

    /** The (i) button of a label, or null when no help is registered for it. */
    function button(label, explicit) {
        const text = lookup(label, explicit);
        if (!text) {
            return null;
        }
        return h('button', {
            type: 'button',
            class: 'info',
            title: 'What is this?',
            'aria-label': 'Help: ' + label,
            onClick: (e) => { e.preventDefault(); e.stopPropagation(); show(label, text); }
        }, 'i');
    }

    /** The one dialog shared by every (i) button; the app renders it once at its root. */
    function dialog() {
        if (!state.open) {
            return null;
        }
        const close = () => { state.open = false; };
        return h('div', {
            class: 'picker-overlay',
            onClick: (e) => { if (e.target === e.currentTarget) { close(); } },
            onKeydown: (e) => { if (e.key === 'Escape') { close(); } }
        }, [
            h('div', { class: 'picker help-dialog', role: 'dialog', 'aria-label': state.title }, [
                h('h3', state.title),
                state.text.split('\n').map((line) => h('p', line)),
                h('div', { class: 'actions' }, [
                    h('button', { type: 'button', class: 'btn primary', onClick: close }, 'Close')
                ])
            ])
        ]);
    }

    S.help = { add, button, dialog, setScope: (s) => { scope = s || ''; } };
})();

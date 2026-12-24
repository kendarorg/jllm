(function () {
    'use strict';

    const { h, reactive } = Vue;

    /**
     * The (i) buttons of the form fields and the one dialog they share. The text of a field is, in order: a text
     * registered with {@code RunnerHelp.add({ 'fieldKey': 'text' })} (any script may add or override), then the
     * {@code help} of the field in benches.json.
     */
    const texts = {};
    const state = reactive({ open: false, title: '', text: '' });

    function add(map) {
        Object.assign(texts, map);
    }

    function button(field) {
        const text = texts[field.key] || field.help;
        if (!text) {
            return null;
        }
        return h('button', {
            type: 'button',
            class: 'info',
            title: 'What is this?',
            'aria-label': 'Help: ' + field.label,
            onClick: (e) => {
                e.preventDefault();
                e.stopPropagation();
                state.title = field.label;
                state.text = text;
                state.open = true;
            }
        }, 'i');
    }

    function dialog() {
        if (!state.open) {
            return null;
        }
        const close = () => { state.open = false; };
        return h('div', { class: 'overlay', onClick: (e) => { if (e.target === e.currentTarget) { close(); } } }, [
            h('div', { class: 'help-dialog', role: 'dialog', 'aria-label': state.title }, [
                h('h3', state.title),
                state.text.split('\n').map((line) => h('p', line)),
                h('button', { type: 'button', class: 'btn', onClick: close }, 'Close')
            ])
        ]);
    }

    window.RunnerHelp = { add, button, dialog };
})();

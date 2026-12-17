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
            h('span', { class: 'label' }, label),
            o.hint ? h('span', { class: 'hint' }, o.hint) : null,
            control
        ]);
    }

    function select(label, value, options, onChange, opts) {
        const o = opts || {};
        return h('label', { class: 'field' + (o.wide ? ' wide' : '') }, [
            h('span', { class: 'label' }, label),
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

    S.ui = { field, select, checkbox, button, notice, card, actions };
})();

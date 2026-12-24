// A page without a browser: linkedom, completed with what the UI needs of forms, focus and window events, and the
// actions of a user. No layout: every box is empty, and only `display: none` hides.
import * as dom from './linkedom/worker.js';

const host = globalThis.__host;
const g = globalThis;
const {document} = dom.parseHTML('<!DOCTYPE html><html><head></head><body><div id="app"></div></body></html>');

for (const [name, value] of Object.entries(dom)) {
  if (/^[A-Z]/.test(name) && !(name in g)) g[name] = value;
}
g.document = document;
g.window = g.self = g;

// as in a browser an element is no plain object: Vue would wrap it in a reactive proxy
Object.defineProperty(dom.Node.prototype, Symbol.toStringTag, {configurable: true, get() { return this.constructor.name; }});

const define = (proto, name, get, set) => Object.defineProperty(proto, name, {configurable: true, get, set});
/** A property with a state of its own, which starts as `initial(element)`. */
const stateful = (proto, name, initial, cast, after = () => {}) => {
  const state = new WeakMap();
  define(proto, name, function () { return state.has(this) ? state.get(this) : initial(this); },
    function (v) { state.set(this, cast(v)); after(this, v); });
};
const text = v => v === null || v === undefined ? '' : String(v);

// ── forms ───────────────────────────────────────────────────────────────────
const {HTMLInputElement: Input, HTMLTextAreaElement: TextArea, HTMLSelectElement: Select, HTMLOptionElement: Option, HTMLElement} = dom;
const caretToEnd = el => { el.selectionStart = el.selectionEnd = el.value.length; };
stateful(Input.prototype, 'value', el => el.getAttribute('value') ?? (/^(checkbox|radio)$/.test(el.type) ? 'on' : ''), text, caretToEnd);
stateful(Input.prototype, 'checked', el => el.hasAttribute('checked'), Boolean);
stateful(TextArea.prototype, 'value', el => el.textContent, text, caretToEnd);
stateful(Option.prototype, 'selected', el => el.hasAttribute('selected'), Boolean, (el, on) => {
  const select = el.closest('select');
  if (on && select && !select.multiple) [...select.options].forEach(o => { if (o !== el && o.selected) o.selected = false; });
});
define(Option.prototype, 'value', function () { return this.getAttribute('value') ?? this.textContent.trim(); },
  function (v) { this.setAttribute('value', text(v)); });
// linkedom has no class of its own for a fieldset; the controls keep their property
for (const type of [HTMLElement, Option]) {
  define(type.prototype, 'disabled', function () { return this.hasAttribute('disabled'); },
    function (v) { this.toggleAttribute('disabled', !!v); });
}
define(Select.prototype, 'multiple', function () { return this.hasAttribute('multiple'); },
  function (v) { this.toggleAttribute('multiple', !!v); });
define(Select.prototype, 'options', function () { return this.querySelectorAll('option'); });
define(Select.prototype, 'selectedIndex', function () { return [...this.options].findIndex(o => o.selected); },
  function (i) { [...this.options].forEach((o, n) => { o.selected = n === i; }); });
define(Select.prototype, 'value', function () { return this.options[this.selectedIndex]?.value ?? ''; },
  function (v) { this.selectedIndex = [...this.options].findIndex(o => o.value === String(v)); });
for (const type of [Input, TextArea]) {
  type.prototype.setSelectionRange = function (from, to) { this.selectionStart = from; this.selectionEnd = to; };
}

/** Disabled itself or by a fieldset around it. */
const isOff = el => !!el.disabled || !!el.closest('fieldset[disabled]');

// ── focus ───────────────────────────────────────────────────────────────────
let active = null;
define(document, 'activeElement', () => active && active.isConnected ? active : document.body);
for (const type of [HTMLElement, dom.SVGElement]) {
  type.prototype.focus = function () {
    if (active === this || isOff(this)) return;
    active?.blur();
    active = this;
    fire(this, 'focus', {}, false);
  };
  type.prototype.blur = function () {
    if (active !== this) return;
    active = null;
    fire(this, 'blur', {}, false);
  };
}

// ── what depends on a layout ────────────────────────────────────────────────
HTMLElement.prototype.scrollIntoView = () => {};
dom.Element.prototype.getBoundingClientRect = () => ({x: 0, y: 0, left: 0, top: 0, right: 0, bottom: 0, width: 0, height: 0});
define(HTMLElement.prototype, 'scrollHeight', () => 0);
g.innerWidth = 1280;
g.innerHeight = 800;
g.getSelection = () => ({toString: () => ''});
g.getComputedStyle = el => el.style;

// ── window ──────────────────────────────────────────────────────────────────
// events of the document reach the window after the document; the listeners of the capture phase, supported on the window
// only, are called by `fire` before the event reaches its target
const listeners = new Map();
const captures = new Map();
const deliver = e => { [...(listeners.get(e.type) || [])].forEach(fn => fn.call(g, e)); };
const isCapture = options => options === true || !!options?.capture;
g.addEventListener = (type, fn, options) => {
  if (isCapture(options)) { captures.set(type, (captures.get(type) || new Set()).add(fn)); return; }
  if (!listeners.has(type)) { listeners.set(type, new Set()); document.addEventListener(type, deliver); }
  listeners.get(type).add(fn);
};
g.removeEventListener = (type, fn, options) => { (isCapture(options) ? captures : listeners).get(type)?.delete(fn); };
g.dispatchEvent = e => { deliver(e); return !e.defaultPrevented; };

const url = new URL(host.base(), host.origin());
export const page = {reloads: 0, clipboard: [], confirms: [], confirmAnswer: true, prompts: [], promptAnswer: null, opened: []};
g.location = {href: url.href, origin: url.origin, protocol: url.protocol, host: url.host, pathname: url.pathname, search: '', hash: '',
  reload: () => { page.reloads++; }};
g.history = {replaceState: (state, title, to) => { const u = new URL(to, g.location.href); g.location.pathname = u.pathname; g.location.search = u.search; }};
const stored = new Map();
g.localStorage = {getItem: k => stored.get(k) ?? null, setItem: (k, v) => { stored.set(k, String(v)); }, removeItem: k => { stored.delete(k); }};
Object.defineProperty(g, 'navigator', {configurable: true, value: {clipboard: {writeText: async t => { page.clipboard.push(t); }}}});
g.confirm = message => { page.confirms.push(message); return page.confirmAnswer; };
g.prompt = message => { page.prompts.push(message); return page.promptAnswer; };
g.CSS = {escape: s => String(s).replace(/[^A-Za-z0-9_\u0080-\uffff-]/g, c => '\\' + c)};
g.open = to => { page.opened.push(to); return null; };

// ── the user ────────────────────────────────────────────────────────────────
function fire(el, type, props = {}, bubbles = true) {
  const e = new dom.Event(type, {bubbles, cancelable: true});
  Object.entries(props).forEach(([k, v]) => Object.defineProperty(e, k, {value: v}));
  e.target = el;
  [...(captures.get(type) || [])].forEach(fn => fn.call(g, e));
  el.dispatchEvent(e);
  return !e.defaultPrevented;
}

const squeeze = s => s.replace(/\s+/g, ' ').trim();

export function visible(el) {
  for (let e = el; e && e.nodeType === 1; e = e.parentElement) {
    if (e.style.display === 'none' || e.hasAttribute('hidden')) return false;
    if (e.localName === 'details' && e !== el && !e.hasAttribute('open') && !e.querySelector('summary')?.contains(el)) return false;
  }
  return el.isConnected;
}

export const all = selector => [...document.querySelectorAll(selector)].filter(visible);

function one(selector) {
  const found = all(selector);
  if (found.length !== 1) throw new Error(found.length + ' visible elements for ' + selector + '\n' + textOf('body'));
  return found[0];
}

export const textOf = selector => all(selector).map(e => squeeze(shownText(e))).join('\n');

function shownText(node) {
  if (node.nodeType === 3) return node.textContent;
  if (node.nodeType !== 1 || !visible(node)) return '';
  const inner = [...node.childNodes].map(shownText).join('');
  return /^(a|b|code|del|em|i|small|span|strong)$/.test(node.localName) ? inner : ' ' + inner + ' ';
}

const nameOf = el => squeeze(el.getAttribute('aria-label') || shownText(el));

/** The control a user would call by that name: a button, a link, a tab or a menu item. */
export function control(name) {
  const known = all('button, a, summary, [role=option]');
  const found = known.filter(e => nameOf(e) === name);
  if (found.length !== 1) throw new Error(found.length + " controls named '" + name + "' among " + JSON.stringify(known.map(nameOf)));
  return found[0];
}

/** The checkbox whose label is `name`, or starts with it. */
function box(name) {
  const known = all('label').filter(l => l.querySelector('input[type=checkbox]'));
  const found = known.filter(l => (nameOf(l) + ' ').startsWith(name + ' '));
  if (found.length !== 1) throw new Error(found.length + " checkboxes labelled '" + name + "' among " + JSON.stringify(known.map(nameOf)));
  return found[0].querySelector('input[type=checkbox]');
}

export const toggle = name => clickOn(box(name));
export const isChecked = name => box(name).checked;
export const isCheckedAt = selector => one(selector).checked;
export const isBoxDisabled = name => isOff(box(name));

function clickOn(el) {
  if (isOff(el)) throw new Error('disabled: ' + nameOf(el));
  if (fire(el, 'mousedown')) el.focus();
  fire(el, 'mouseup');
  const box = el.localName === 'input' && /^(checkbox|radio)$/.test(el.type);
  const before = el.checked;
  if (box) el.checked = el.type === 'radio' || !before;
  if (!fire(el, 'click', {clientX: 0, clientY: 0})) { if (box) el.checked = before; return; }
  if (box && el.checked !== before) { fire(el, 'input'); fire(el, 'change'); }
  if (el.localName === 'summary') el.parentElement.toggleAttribute('open');
  if (el.localName === 'button' && !/^(button|reset)$/.test(el.getAttribute('type') || '')) submit(el);
}

function submit(el) {
  const form = el.closest('form');
  if (!form) return;
  // the browser refuses to submit an empty required field
  const missing = [...form.querySelectorAll('[required]')].find(f => !f.disabled && f.value === '');
  if (missing) missing.focus(); else fire(form, 'submit');
}

export const click = selector => clickOn(one(selector));
export const clickControl = name => clickOn(control(name));

export function type(selector, value) {
  const el = one(selector);
  if (isOff(el) || el.hasAttribute('readonly')) throw new Error('not editable: ' + selector);
  el.focus();
  el.value = value;
  fire(el, 'input');
  fire(el, 'change');
}

export function select(selector, value) {
  const el = one(selector);
  if (isOff(el) || el.hasAttribute('readonly')) throw new Error('not editable: ' + selector);
  if (![...el.options].some(o => o.value === value)) throw new Error('no option ' + value + ' in ' + selector);
  el.value = value;
  fire(el, 'input');
  fire(el, 'change');
}

/** A key pressed where the focus is. */
export function press(key) {
  const el = document.activeElement;
  if (!fire(el, 'keydown', {key, shiftKey: false}) || key !== 'Enter') return;
  if (el.localName === 'button') clickOn(el);
  else if (el.localName === 'input') submit(el);
}

export const contextMenu = selector => { fire(one(selector), 'contextmenu', {clientX: 0, clientY: 0}); };
export const valueOf = selector => one(selector).value;
export const htmlOf = selector => one(selector).innerHTML;
export const isDisabled = name => isOff(control(name));
export const focused = () => nameOf(document.activeElement);

// ── mounting ────────────────────────────────────────────────────────────────
export function mount(vue, component, props) {
  const emitted = [];
  const on = {};
  (component.emits || []).forEach(name => {
    on['on' + name.split('-').map(p => p[0].toUpperCase() + p.slice(1)).join('')] = (...args) => { emitted.push([name, ...args]); };
  });
  vue.createApp(component, {...props, ...on}).mount('#app');
  page.emitted = emitted;
}

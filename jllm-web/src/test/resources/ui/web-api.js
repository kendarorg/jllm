// The browser globals without a DOM that GraalJS lacks, over the Java side of the tests (`__host`, see UiRuntime).
const host = globalThis.__host;

const show = v => v instanceof Error ? v.stack || String(v) : typeof v === 'string' ? v : JSON.stringify(v) ?? String(v);
const logger = level => (...args) => host.log(level, args.map(show).join(' '));
globalThis.console = {log: logger('log'), info: logger('log'), debug: logger('log'), warn: logger('warn'), error: logger('error')};

// ── timers: the clock is the one of the Java side ───────────────────────────
globalThis.setTimeout = (fn, ms, ...args) => host.timer(() => { fn(...args); }, Math.trunc(Number(ms) || 0), false);
globalThis.setInterval = (fn, ms, ...args) => host.timer(() => { fn(...args); }, Math.trunc(Number(ms) || 0), true);
globalThis.clearTimeout = globalThis.clearInterval = id => { if (typeof id === 'number') host.clearTimer(id); };
globalThis.requestAnimationFrame = fn => setTimeout(() => fn(Date.now()), 16);
globalThis.cancelAnimationFrame = clearTimeout;
globalThis.queueMicrotask = fn => { Promise.resolve().then(fn); };

// ── abort ───────────────────────────────────────────────────────────────────
const abortError = () => Object.assign(new Error('The operation was aborted'), {name: 'AbortError'});

globalThis.AbortController = class AbortController {
  constructor() {
    const listeners = new Set();
    this.signal = {
      aborted: false,
      addEventListener: (type, fn) => { if (type === 'abort') listeners.add(fn); },
      removeEventListener: (type, fn) => { listeners.delete(fn); },
    };
    this.abort = () => {
      if (this.signal.aborted) return;
      this.signal.aborted = true;
      [...listeners].forEach(fn => fn());
    };
  }
};

// ── urls ────────────────────────────────────────────────────────────────────
const encodeForm = s => encodeURIComponent(s).replace(/%20/g, '+').replace(/[!'()~]/g, c => '%' + c.charCodeAt(0).toString(16).toUpperCase());
const decodeForm = s => decodeURIComponent(s.replace(/\+/g, ' '));

globalThis.URLSearchParams = class URLSearchParams {
  #list = [];
  constructor(init = '') {
    if (typeof init === 'string') {
      init.replace(/^\?/, '').split('&').filter(Boolean).forEach(p => {
        const i = p.indexOf('=');
        this.#list.push(i < 0 ? [decodeForm(p), ''] : [decodeForm(p.slice(0, i)), decodeForm(p.slice(i + 1))]);
      });
    } else Object.entries(init).forEach(([k, v]) => this.#list.push([k, String(v)]));
  }
  get(k) { const e = this.#list.find(x => x[0] === k); return e ? e[1] : null; }
  has(k) { return this.#list.some(x => x[0] === k); }
  append(k, v) { this.#list.push([k, String(v)]); }
  set(k, v) { this.delete(k); this.append(k, v); }
  delete(k) { this.#list = this.#list.filter(x => x[0] !== k); }
  toString() { return this.#list.map(([k, v]) => encodeForm(k) + '=' + encodeForm(v)).join('&'); }
};

/** http(s) only. The path is normalized as browsers do: '\' is '/', and '%2e' counts as '.' in a dot segment. */
globalThis.URL = class URL {
  constructor(url, base) {
    const text = String(url).replace(/[\t\n\r]/g, '').trim();
    let m = /^(https?:)[\\/]{2}([^\\/?#]+)([^?#]*)(\?[^#]*)?(#.*)?$/i.exec(text);
    if (!m) {
      if (base === undefined || /^[a-z][a-z0-9+.-]*:/i.test(text)) throw new TypeError('Invalid URL: ' + text);
      const b = new URL(base);
      if (/^[\\/]{2}/.test(text)) return new URL(b.protocol + text);
      const r = /^([^?#]*)(\?[^#]*)?(#.*)?$/.exec(text);
      const path = r[1] === '' ? b.pathname : /^[\\/]/.test(r[1]) ? r[1] : b.pathname.replace(/[^/]*$/, '') + r[1];
      m = [null, b.protocol, b.host, path, r[1] === '' && r[2] === undefined ? b.search : r[2], r[3]];
    }
    this.protocol = m[1].toLowerCase();
    this.host = m[2].toLowerCase();
    this.origin = this.protocol + '//' + this.host;
    const out = [];
    const segments = (m[3] || '/').replace(/\\/g, '/').slice(1).split('/');
    segments.forEach((s, i) => {
      const dots = s.replace(/%2e/gi, '.');
      const last = i === segments.length - 1;
      if (dots === '..') { out.pop(); if (last) out.push(''); }
      else if (dots === '.') { if (last) out.push(''); }
      else out.push(s.replace(/[\s"<>`{}\u007f-\uffff]+/g, encodeURIComponent));
    });
    this.pathname = '/' + out.join('/');
    this.search = m[4] && m[4] !== '?' ? m[4] : '';
    this.hash = m[5] && m[5] !== '#' ? m[5] : '';
    this.href = this.origin + this.pathname + this.search + this.hash;
  }
  get searchParams() { return new URLSearchParams(this.search); }
  toString() { return this.href; }
};

/** Base64 to one character per byte; the DOM reads its entity tables with it. */
globalThis.atob = text => host.atob(text);

// ── network ─────────────────────────────────────────────────────────────────
globalThis.fetch = (url, opts = {}) => new Promise((resolve, reject) => {
  if (opts.signal) {
    if (opts.signal.aborted) { reject(abortError()); return; }
    opts.signal.addEventListener('abort', () => reject(abortError()));
  }
  const body = opts.body ?? null;
  if (body !== null && typeof body !== 'string') throw new TypeError('The UI tests send text bodies only');
  host.fetch(opts.method || 'GET', String(url), JSON.stringify(opts.headers || {}), body, (status, type, text) => {
    if (status === 0) { reject(new TypeError('Failed to fetch')); return; }
    resolve({
      status, ok: status >= 200 && status < 300,
      headers: {get: name => String(name).toLowerCase() === 'content-type' ? type : null},
      text: async () => text,
      json: async () => JSON.parse(text),
    });
  });
});

/** Unlike in a browser a lost stream is not reopened here: it ends as CLOSED, and the page has to connect again. */
globalThis.EventSource = class EventSource {
  static CONNECTING = 0;
  static OPEN = 1;
  static CLOSED = 2;
  #listeners = new Map();
  #id;
  constructor(url) {
    this.url = String(url);
    this.readyState = EventSource.CONNECTING;
    this.#id = host.openEvents(this.url, (kind, type, data) => {
      if (this.readyState === EventSource.CLOSED) return;
      if (kind === 'open') { this.readyState = EventSource.OPEN; this.onopen?.({type: 'open'}); }
      else if (kind === 'event') (this.#listeners.get(type) || []).forEach(fn => fn({type, data}));
      else { this.readyState = EventSource.CLOSED; this.onerror?.({type: 'error'}); }
    });
  }
  addEventListener(type, fn) { this.#listeners.set(type, [...(this.#listeners.get(type) || []), fn]); }
  close() { this.readyState = EventSource.CLOSED; host.closeEvents(this.#id); }
};

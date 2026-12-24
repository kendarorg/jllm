/**
 * The bridge between the page of a plugin, which runs in a sandboxed frame without session or origin, and the API of
 * that plugin. No Vue and no global state here: the window, the frame and fetch are given by the caller.
 *
 * Page to host: {type: 'jllm:request', id, method, path, body}
 * Host to page: {type: 'jllm:response', id, status, body}, {type: 'jllm:event', event, data}, {type: 'jllm:theme', theme}
 */
const METHODS = ['GET', 'POST', 'PUT', 'DELETE'];
const PLUGIN_ID = /^[a-z][a-z0-9-]{1,31}$/;
const CONTROL = /[\u0000-\u001f\u007f]/;

const refuse = why => { throw new Error('Refused path: ' + why); };

/** Refuses a path that a server could read as leaving its folder, at whatever level of decoding. */
function checkPath(path) {
  // the path as sent must be valid: this also refuses the overlong forms of '.' and '/'
  try { decodeURIComponent(path); } catch (e) { refuse('invalid encoding'); }
  let text = path;
  for (;;) {
    if (CONTROL.test(text)) refuse('control character');
    if (text.includes('\\')) refuse('backslash');
    if (text.includes('//')) refuse('empty segment');
    // a server drops what follows ';' in a segment: '..;x' is '..'
    if (text.split('/').some(s => /^\.{1,2}$/.test(s.split(';')[0].trim()))) refuse('dot segment');
    const decoded = text.replace(/%([0-7][0-9a-f])/gi, (m, hex) => String.fromCharCode(parseInt(hex, 16)));
    if (decoded === text) return;
    // an encoded slash must not add a segment
    if (decoded.split('/').length !== text.split('/').length) refuse('encoded slash');
    text = decoded;
  }
}

/**
 * The address of a request of the page of plugin `id`: always below /api/plugins/<id>/. `path` is relative to that
 * folder, with or without a leading '/', and may carry a query.
 *
 * @throws Error when the path could mean anything else
 */
export function pluginUrl(id, path, origin) {
  if (typeof id !== 'string' || !PLUGIN_ID.test(id)) refuse('invalid plugin id');
  if (typeof path !== 'string') refuse('not a text');
  if (CONTROL.test(path)) refuse('control character');
  if (path.includes('#')) refuse('fragment');
  const q = path.indexOf('?');
  const name = q < 0 ? path : path.slice(0, q);
  if (/^[^/]*:/.test(name)) refuse('scheme');
  if (name.includes(';')) refuse('path parameter');
  checkPath(name);
  const prefix = '/api/plugins/' + id + '/';
  const url = new URL(prefix + name.replace(/^\//, '') + (q < 0 ? '' : path.slice(q)), origin);
  // what the browser will really request, after its own normalization
  if (url.origin !== new URL(origin).origin || !url.pathname.startsWith(prefix)) refuse('outside the plugin');
  checkPath(url.pathname);
  return url.pathname + url.search;
}

/** Reads a text/event-stream: call the returned function with each piece of text; onEvent(name, data) per event. */
export function sseParser(onEvent) {
  let rest = '', name = '', data = [];
  const line = l => {
    if (l === '') {
      if (data.length) onEvent(name || 'message', data.join('\n'));
      name = ''; data = [];
      return;
    }
    const i = l.indexOf(':');
    if (i === 0) return;   // a comment
    const field = i < 0 ? l : l.slice(0, i);
    const value = i < 0 ? '' : l.slice(i + 1).replace(/^ /, '');
    if (field === 'event') name = value;
    else if (field === 'data') data.push(value);
  };
  return text => {
    rest += text;
    // a '\r' at the end may be the first half of '\r\n'
    const lines = rest.split(/\r\n|\n|\r(?!$)/);
    rest = lines.pop();
    lines.forEach(line);
  };
}

const json = text => { try { return JSON.parse(text); } catch (e) { return text; } };

/**
 * Serves the page in `frame` until the returned `stop` is called. `start` sends the theme and opens the event stream:
 * call it when the page has loaded. The only messages ever posted are the three of the contract, and they carry
 * nothing but the plugin's own answers and events: the frame has no origin, so they cannot be addressed to one.
 *
 * @param o {id, frame, win, theme(), fetch?, retryMs?}
 */
export function openBridge(o) {
  const request = o.fetch || ((url, opts) => o.win.fetch(url, opts));
  const origin = o.win.location.origin;
  const off = new AbortController();
  let started = false, retry = null;

  const send = msg => {
    if (!off.signal.aborted && o.frame.contentWindow) o.frame.contentWindow.postMessage(msg, '*');
  };

  async function answer(m) {
    const reply = (status, body) => send({type: 'jllm:response', id: m.id, status, body});
    let url, opts;
    try {
      const method = String(m.method || 'GET').toUpperCase();
      if (!METHODS.includes(method)) throw new Error('Refused method');
      url = pluginUrl(o.id, m.path, origin);
      opts = {method, headers: {'Content-Type': 'application/json'}, redirect: 'error', signal: off.signal};
      if (method !== 'GET' && m.body !== undefined) opts.body = JSON.stringify(m.body);
    } catch (e) {
      reply(400, {error: e.message});
      return;
    }
    try {
      const r = await request(url, opts);
      // the stream never ends, and its events are pushed anyway
      if ((r.headers.get('Content-Type') || '').startsWith('text/event-stream')) {
        if (r.body) r.body.cancel().catch(() => {});
        reply(400, {error: 'Events are sent as jllm:event messages'});
        return;
      }
      const text = await r.text();
      reply(r.status, text === '' ? null : json(text));
    } catch (e) {
      reply(0, {error: 'The server did not answer'});
    }
  }

  function onMessage(e) {
    if (!e.source || e.source !== o.frame.contentWindow) return;
    const m = e.data;
    if (!m || typeof m !== 'object' || m.type !== 'jllm:request') return;
    if (typeof m.id !== 'string' && typeof m.id !== 'number') return;
    answer(m);
  }

  // not an EventSource: it only gives the events whose name is known in advance
  async function events() {
    let again = true;
    try {
      const r = await request(pluginUrl(o.id, 'events', origin),
        {headers: {Accept: 'text/event-stream'}, redirect: 'error', cache: 'no-store', signal: off.signal});
      if (r.ok && r.body) {
        const parse = sseParser((event, data) => send({type: 'jllm:event', event, data: json(data)}));
        const reader = r.body.getReader(), decoder = new TextDecoder();
        for (;;) {
          const {done, value} = await reader.read();
          if (done) break;
          parse(decoder.decode(value, {stream: true}));
        }
      } else {
        again = r.status >= 500;   // signed out, or the plugin is gone: asking again does not help
      }
    } catch (e) { /* the server is away, or the bridge was stopped */ }
    if (again && !off.signal.aborted) retry = setTimeout(events, o.retryMs || 3000);
  }

  o.win.addEventListener('message', onMessage);
  return {
    start() {
      if (started || off.signal.aborted) return;
      started = true;
      this.sendTheme();
      events();
    },
    sendTheme() { send({type: 'jllm:theme', theme: o.theme()}); },
    stop() {
      o.win.removeEventListener('message', onMessage);
      clearTimeout(retry);
      off.abort();
    },
  };
}

/** 'dark' or 'light', from a colour of the page as the browser reports it: rgb(r, g, b). */
export function themeOf(color) {
  const c = (String(color).match(/[\d.]+/g) || []).map(Number);
  return c.length >= 3 && 0.299 * c[0] + 0.587 * c[1] + 0.114 * c[2] > 140 ? 'light' : 'dark';
}

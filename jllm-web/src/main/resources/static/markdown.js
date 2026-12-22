// A small, safe markdown renderer shared by the chat and the legal pages. Everything is escaped first, so no raw HTML
// ever passes through; only the tags built here are emitted. Links are limited to http:, https: and mailto:.
// Images never load: `![alt](url)` becomes a plain link (or plain text). No syntax highlighting, no bare-URL linking.
// Built to be re-rendered on every streaming delta: one pass over the lines, only bounded regexes, and a length guard.

const MAX_TEXT = 200000;     // above this: escaped plain text
const MAX_INLINE = 20000;    // above this per line: no inline formatting
const MAX_DEPTH = 4;         // nested blockquotes
const MAX_LIST_DEPTH = 8;

const esc = s => String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
  .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
const SAFE_URL = /^(?:https?:|mailto:)/i;

function inline(s) {
  if (s.length > MAX_INLINE) return esc(s);
  const stash = [];
  const hold = html => { stash.push(html); return '\uFDD0' + (stash.length - 1) + '\uFDD1'; };
  let t = esc(s.replace(/[\uFDD0\uFDD1]/g, ''));
  t = t.replace(/`([^`\n]+)`/g, (m, c) => hold('<code>' + c + '</code>'));
  // images never load: a link to the url (when safe) with the alt text, else plain text
  t = t.replace(/!\[([^\[\]\n]{0,300})\]\(([^)\s]{1,2000})\)/g, (m, alt, url) => SAFE_URL.test(url)
    ? hold('<a href="' + url + '" rel="noopener noreferrer" target="_blank">' + (alt || url) + '</a>')
    : hold(alt || m));
  t = t.replace(/\[([^\[\]\n]{1,300})\]\(([^)\s]{1,2000})\)/g, (m, text, url) => SAFE_URL.test(url)
    ? hold('<a href="' + url + '" rel="noopener noreferrer" target="_blank">') + text + hold('</a>')
    : m);
  t = t.replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>');
  t = t.replace(/\*([^*\n]+)\*/g, '<em>$1</em>');
  t = t.replace(/~~([^~\n]+)~~/g, '<del>$1</del>');
  return t.replace(/\uFDD0(\d+)\uFDD1/g, (m, i) => stash[+i]);
}

// the closing #s of a heading and the spaces around them, in linear time (a regex backtracks on long runs of spaces)
const withoutClosingHashes = s => {
  const t = s.trimEnd();
  let end = t.length;
  while (end > 0 && t[end - 1] === '#') end--;
  return (end > 0 && end < t.length && /\s/.test(t[end - 1]) ? t.slice(0, end) : t).trim();
};

const HEADING = /^ {0,3}(#{1,6})(?:\s+(.*))?$/;
const FENCE = /^ {0,3}(`{3,}|~{3,})\s*([^\s`]*)/;
const HR = /^ {0,3}([-*_])(?: *\1){2,} *$/;
const ITEM = /^( *)([-*+]|\d{1,9}[.)])\s+(.*)$/;
const QUOTE = /^ {0,3}>/;
const TASK = /^\[([ xX])\]\s+/;

const splitRow = line => {
  let t = line.trim().replace(/\\\|/g, '\uFDD2');
  if (t.startsWith('|')) t = t.slice(1);
  if (t.endsWith('|')) t = t.slice(0, -1);
  return t.split('|').map(c => c.trim().replace(/\uFDD2/g, '|'));
};
const isSep = line => {
  if (line.indexOf('-') < 0 || line.length > 2000) return false;
  const cells = splitRow(line);
  return cells.length > 0 && cells.every(c => /^:?-+:?$/.test(c));
};
const alignOf = c => c.startsWith(':') ? (c.endsWith(':') ? 'al-c' : 'al-l') : (c.endsWith(':') ? 'al-r' : '');
const startsBlock = (line, next) => HEADING.test(line) || FENCE.test(line) || HR.test(line) || ITEM.test(line)
  || QUOTE.test(line) || (line.indexOf('|') >= 0 && next !== undefined && isSep(next));

function blocks(lines, opts, depth) {
  const out = [];
  let para = [];
  const flushPara = () => {
    if (para.length) { out.push('<p>' + para.map(inline).join(opts.breaks ? '<br>' : ' ') + '</p>'); para = []; }
  };
  let i = 0;
  while (i < lines.length) {
    const line = lines[i];
    let m;
    if (!line.trim()) { flushPara(); i++; continue; }
    if ((m = FENCE.exec(line))) {
      flushPara();
      const ch = m[1][0], len = m[1].length;
      const lang = /^[A-Za-z0-9_+#.-]{1,30}$/.test(m[2]) ? m[2] : '';
      const code = [];
      i++;
      while (i < lines.length) {
        const t = lines[i].trim();
        if (t.length >= len && t[0] === ch && t.split(ch).join('') === '') { i++; break; }
        code.push(lines[i]); i++;
      }
      out.push('<div class="codeblock"><div class="code-head"><span class="code-lang">' + esc(lang) + '</span>'
        + (opts.copyButton ? '<button type="button" class="code-copy" aria-label="Copy code">Copy</button>' : '')
        + '</div><pre' + (lang ? ' data-lang="' + esc(lang) + '"' : '') + '><code'
        + (lang ? ' class="lang-' + esc(lang) + '"' : '') + '>' + esc(code.join('\n')) + '</code></pre></div>');
      continue;
    }
    if ((m = HEADING.exec(line))) {
      flushPara();
      const h = Math.min(6, m[1].length + opts.headingOffset);
      const text = withoutClosingHashes(m[2] || '');
      out.push('<h' + h + '>' + inline(text) + '</h' + h + '>');
      i++; continue;
    }
    if (HR.test(line)) { flushPara(); out.push('<hr>'); i++; continue; }
    if (QUOTE.test(line) && depth < MAX_DEPTH) {
      flushPara();
      const inner = [];
      while (i < lines.length && QUOTE.test(lines[i])) { inner.push(lines[i].replace(/^ {0,3}> ?/, '')); i++; }
      out.push('<blockquote>' + blocks(inner, opts, depth + 1) + '</blockquote>');
      continue;
    }
    if (line.indexOf('|') >= 0 && i + 1 < lines.length && isSep(lines[i + 1])) {
      flushPara();
      const head = splitRow(line);
      const al = splitRow(lines[i + 1]).map(alignOf);
      i += 2;
      const cell = (tag, c, k) => '<' + tag + (al[k] ? ' class="' + al[k] + '"' : '') + '>' + inline(c || '') + '</' + tag + '>';
      let html = '<div class="table-wrap"><table><thead><tr>' + head.map((c, k) => cell('th', c, k)).join('') + '</tr></thead><tbody>';
      while (i < lines.length && lines[i].trim() && lines[i].indexOf('|') >= 0 && !FENCE.test(lines[i])) {
        const row = splitRow(lines[i]);
        html += '<tr>' + head.map((_, k) => cell('td', row[k], k)).join('') + '</tr>';
        i++;
      }
      out.push(html + '</tbody></table></div>');
      continue;
    }
    if ((m = ITEM.exec(line))) {
      flushPara();
      const stack = [];   // {indent, tag, li}
      const closeLevel = () => { const l = stack.pop(); out.push((l.li ? '</li>' : '') + '</' + l.tag + '>'); };
      while (i < lines.length) {
        const cur = lines[i];
        const it = ITEM.exec(cur);
        if (it && !HR.test(cur)) {
          const ind = it[1].length;
          const tag = /^\d/.test(it[2]) ? 'ol' : 'ul';
          while (stack.length > 1 && ind < stack[stack.length - 1].indent) closeLevel();
          let top = stack[stack.length - 1];
          if (top && ind > top.indent && stack.length < MAX_LIST_DEPTH) top = null;
          else if (top) {
            if (top.li) { out.push('</li>'); top.li = false; }
            if (top.tag !== tag) { closeLevel(); top = null; }
          }
          if (!top) { out.push('<' + tag + '>'); stack.push({indent: ind, tag, li: false}); top = stack[stack.length - 1]; }
          let text = it[3];
          let cls = '', box = '';
          const tk = TASK.exec(text);
          if (tk) {
            cls = ' class="task"';
            box = '<input type="checkbox" disabled' + (tk[1] === ' ' ? '' : ' checked') + '> ';
            text = text.slice(tk[0].length);
          }
          out.push('<li' + cls + '>' + box + inline(text));
          top.li = true;
          i++;
        } else if (cur.trim() && /^\s+/.test(cur) && !FENCE.test(cur) && stack.length) {
          out.push((opts.breaks ? '<br>' : ' ') + inline(cur.trim()));   // continuation of the open item
          i++;
        } else if (!cur.trim() && i + 1 < lines.length && ITEM.test(lines[i + 1])) {
          i++;   // a blank line between items keeps the list going
        } else break;
      }
      while (stack.length) closeLevel();
      continue;
    }
    para.push(line.trim());
    i++;
    // a paragraph ends where another block starts
    if (i < lines.length && lines[i].trim() && startsBlock(lines[i], lines[i + 1])) flushPara();
  }
  flushPara();
  return out.join('\n');
}

/**
 * @param md the markdown text
 * @param opts breaks: a single newline in a paragraph is a line break (default true);
 *   headingOffset: added to the heading level (default 2: # -> h3, to sit under the page title);
 *   copyButton: code blocks carry a Copy button for the host to wire (default true)
 */
export function renderMarkdown(md, opts) {
  const o = Object.assign({breaks: true, headingOffset: 2, copyButton: true}, opts);
  const text = String(md == null ? '' : md).replace(/\r\n?/g, '\n').replace(/\t/g, '    ');
  if (text.length > MAX_TEXT) return '<p>' + esc(text).replace(/\n/g, '<br>') + '</p>';
  return blocks(text.split('\n'), o, 0);
}

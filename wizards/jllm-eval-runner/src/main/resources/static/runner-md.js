// Small Markdown renderer for the result files: headings, tables, lists, fenced code, inline code, bold, links.
// Every piece of text is escaped first. Relative links become data-path links the page opens itself.
(function () {
    'use strict';

    function esc(s) {
        return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;');
    }

    function join(base, rel) {
        if (rel.startsWith('/')) return rel.slice(1);
        const parts = base ? base.split('/') : [];
        for (const p of rel.split('/')) {
            if (p === '..') parts.pop();
            else if (p !== '.' && p !== '') parts.push(p);
        }
        return parts.join('/');
    }

    function inline(text, dir) {
        const codes = [];
        let s = text.replace(/`([^`]+)`/g, (m, c) => {
            codes.push('<code>' + esc(c) + '</code>');
            return '\uFDD0' + (codes.length - 1) + '\uFDD0';
        });
        const links = [];
        s = s.replace(/\[([^\]]+)\]\(([^)\s]+)\)/g, (m, label, url) => {
            let html;
            if (/^https?:\/\//i.test(url)) {
                html = '<a href="' + esc(url) + '" target="_blank" rel="noopener noreferrer">' + esc(label) + '</a>';
            } else {
                const clean = url.split('#')[0];
                html = clean
                    ? '<a data-path="' + esc(join(dir, clean)) + '">' + esc(label) + '</a>'
                    : esc(label);
            }
            links.push(html);
            return '\uFDD1' + (links.length - 1) + '\uFDD1';
        });
        s = esc(s).replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>');
        s = s.replace(/\uFDD1(\d+)\uFDD1/g, (m, i) => links[+i]);
        return s.replace(/\uFDD0(\d+)\uFDD0/g, (m, i) => codes[+i]);
    }

    function cells(line) {
        let l = line.trim();
        if (l.startsWith('|')) l = l.slice(1);
        if (l.endsWith('|')) l = l.slice(0, -1);
        return l.split('|').map(c => c.trim());
    }

    function render(md, path) {
        const dir = path && path.includes('/') ? path.slice(0, path.lastIndexOf('/')) : '';
        const lines = md.replace(/\r\n?/g, '\n').split('\n');
        const out = [];
        let i = 0;
        while (i < lines.length) {
            const line = lines[i];
            if (/^```/.test(line)) {
                const code = [];
                i++;
                while (i < lines.length && !/^```/.test(lines[i])) code.push(lines[i++]);
                i++;
                out.push('<pre><code>' + esc(code.join('\n')) + '</code></pre>');
                continue;
            }
            const h = line.match(/^(#{1,6})\s+(.*)$/);
            if (h) {
                out.push('<h' + h[1].length + '>' + inline(h[2], dir) + '</h' + h[1].length + '>');
                i++;
                continue;
            }
            if (line.trim().startsWith('|') && i + 1 < lines.length && /^\s*\|?\s*:?-{2,}/.test(lines[i + 1])) {
                const head = cells(line);
                i += 2;
                const rows = [];
                while (i < lines.length && lines[i].trim().startsWith('|')) rows.push(cells(lines[i++]));
                out.push('<table><thead><tr>' + head.map(c => '<th>' + inline(c, dir) + '</th>').join('')
                    + '</tr></thead><tbody>' + rows.map(r => '<tr>' + r.map(c => '<td>' + inline(c, dir) + '</td>').join('') + '</tr>').join('')
                    + '</tbody></table>');
                continue;
            }
            if (/^\s*([-*]|\d+\.)\s+/.test(line)) {
                const ordered = /^\s*\d+\./.test(line);
                const items = [];
                while (i < lines.length && lines[i].trim() !== '' && !/^#/.test(lines[i])) {
                    const m = lines[i].match(/^\s*([-*]|\d+\.)\s+(.*)$/);
                    if (m) items.push(m[2]);
                    else if (items.length) items[items.length - 1] += ' ' + lines[i].trim();
                    i++;
                }
                const tag = ordered ? 'ol' : 'ul';
                out.push('<' + tag + '>' + items.map(t => '<li>' + inline(t, dir) + '</li>').join('') + '</' + tag + '>');
                continue;
            }
            if (line.trim() === '') {
                i++;
                continue;
            }
            const para = [];
            while (i < lines.length && lines[i].trim() !== '' && !/^(#|```|\s*\||\s*[-*]\s)/.test(lines[i])) para.push(lines[i++]);
            if (!para.length) para.push(lines[i++]);
            out.push('<p>' + inline(para.join(' '), dir) + '</p>');
        }
        return out.join('\n');
    }

    window.RunnerMarkdown = { render: render, escape: esc };
})();

// CPU benchmark of the feasibility spike: the same body runs in the in-process engine (run_js) and in the container
// runner. Returns the checksum so a wrong result is visible. Pure computation: no tools, no console output.
function fib(n) { return n < 2 ? n : fib(n - 1) + fib(n - 2); }
const a = [];
for (let i = 0; i < 200000; i++) a.push((i * 7919) % 100003);
a.sort((x, y) => x - y);
let s = '';
for (let i = 0; i < 20000; i++) s += String.fromCharCode(97 + (i % 26));
const words = {};
for (let i = 0; i < 20000; i++) { const k = s.substr(i, 3); words[k] = (words[k] || 0) + 1; }
const json = JSON.stringify(a.slice(0, 20000));
return [fib(27), a[1000], Object.keys(words).length, JSON.parse(json).length];

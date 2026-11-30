(function () {
    var cfg = window.DASH;
    var COLORS = ['#4e79a7', '#f28e2b', '#e15759', '#76b7b2', '#59a14f', '#edc948',
                  '#b07aa1', '#ff9da7', '#9c755f', '#bab0ac'];

    function fmt(v) {
        return v.toLocaleString(undefined, {minimumFractionDigits: 2, maximumFractionDigits: 2});
    }

    function qs(params) {
        return Object.keys(params)
            .filter(function (k) { return params[k] !== null && params[k] !== undefined; })
            .map(function (k) { return encodeURIComponent(k) + '=' + encodeURIComponent(params[k]); })
            .join('&');
    }

    function getJson(url) {
        return fetch(url, {credentials: 'same-origin', headers: {'Accept': 'application/json'}})
            .then(function (r) {
                if (!r.ok) { throw new Error('HTTP ' + r.status); }
                return r.json();
            });
    }

    /** Doughnut with drill-down into sub-categories; `stack` keeps the path of {id, label}. */
    function drillChart(prefix, type) {
        var canvas = document.getElementById(prefix + '-chart');
        var back = document.getElementById(prefix + '-back');
        var crumb = document.getElementById(prefix + '-crumb');
        var empty = document.getElementById(prefix + '-empty');
        var stack = [];
        var chart = null;
        var slices = [];

        function load() {
            var parent = stack.length ? stack[stack.length - 1] : null;
            var url = cfg.byCategoryUrl + '?' + qs({
                type: type, from: cfg.from, to: cfg.to, parentId: parent ? parent.id : null
            });
            getJson(url).then(function (data) {
                slices = data;
                render();
            }).catch(function (e) { console.error(e); });
        }

        function render() {
            back.hidden = stack.length === 0;
            crumb.textContent = stack.map(function (s) { return s.label; }).join(' > ');
            empty.hidden = slices.length > 0;
            canvas.parentNode.hidden = slices.length === 0;
            if (chart) { chart.destroy(); chart = null; }
            if (!slices.length) { return; }
            chart = new Chart(canvas, {
                type: 'doughnut',
                data: {
                    labels: slices.map(function (s) { return s.label; }),
                    datasets: [{
                        data: slices.map(function (s) { return s.value; }),
                        backgroundColor: slices.map(function (s, i) { return COLORS[i % COLORS.length]; })
                    }]
                },
                options: {
                    maintainAspectRatio: false,
                    plugins: {
                        legend: {position: 'right'},
                        tooltip: {callbacks: {label: function (c) { return ' ' + c.label + ': ' + fmt(c.parsed); }}}
                    },
                    onClick: function (evt, items) {
                        if (!items.length) { return; }
                        var s = slices[items[0].index];
                        if (s.drill) {
                            stack.push({id: s.id, label: s.label});
                            load();
                        }
                    },
                    onHover: function (evt, items) {
                        var s = items.length ? slices[items[0].index] : null;
                        evt.native.target.style.cursor = s && s.drill ? 'pointer' : 'default';
                    }
                }
            });
        }

        back.addEventListener('click', function () { stack.pop(); load(); });
        load();
    }

    function monthlyChart() {
        getJson(cfg.monthlyUrl + '?' + qs({from: cfg.from, to: cfg.to})).then(function (d) {
            new Chart(document.getElementById('monthly-chart'), {
                type: 'bar',
                data: {
                    labels: d.labels,
                    datasets: [
                        {label: 'Income', data: d.income, backgroundColor: '#59a14f'},
                        {label: 'Expenses', data: d.expense, backgroundColor: '#e15759'}
                    ]
                },
                options: {
                    maintainAspectRatio: false,
                    scales: {y: {beginAtZero: true}},
                    plugins: {
                        tooltip: {callbacks: {label: function (c) { return ' ' + c.dataset.label + ': ' + fmt(c.parsed.y); }}}
                    }
                }
            });
        }).catch(function (e) { console.error(e); });
    }

    drillChart('expense', 'EXPENSE');
    drillChart('income', 'INCOME');
    monthlyChart();
})();

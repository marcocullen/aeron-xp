import { HistoryChart, Histogram, Sparkline, StagesChart, bucketRange, readColours } from './charts.js';
import { count, duration, rate } from './format.js';
import { instanceProblems, instances, overview } from './instances.js';
import { CLOCK_STEP_NANOS, MIN_SAMPLES_BEYOND, Model, enoughSamples, isPerTier, isTrouble, samplesBeyond, stageId, sum } from './model.js';
import { $, el } from './page.js';
import { Stream } from './stream.js';

const PERCENTILES = [['p50', 'p50', 50], ['p90', 'p90', 90], ['p99', 'p99', 99], ['p999', 'p99.9', 99.9]];
const TAIL = [['p9999', 'p99.99', 99.99], ['p99999', 'p99.999', 99.999]];

/** What each counter means, for those we know. Any other is shown under its own name. */
const COUNTER_NAMES = {
    withdrawalsPublished: 'Withdrawals sent',
    malformed: 'Refused: malformed',
    unknownSymbol: 'Refused: unknown symbol',
    unknownLp: 'Refused: unknown LP',
    priceOutOfRange: 'Refused: price out of range',
    tooManyBands: 'Refused: too many bands',
    badSize: 'Refused: bad size',
    badPrice: 'Refused: bad price',
    crossed: 'Refused: crossed',
    notSpot: 'Refused: not spot',
    badLevel: 'Refused: bad level',
    ticksMissed: 'Vendor ticks missed',
    sequenceResets: 'Vendor sequence resets',
    notConnected: 'Waited: no subscriber',
    backPressured: 'Waited: back pressure',
    conflated: 'Conflated on arrival',
    readBoundReached: 'Priced with more to read',
    booksTaken: 'Quotes sent, House too',
    booksRefused: 'Client quotes refused',
    clientNotConnected: 'Refused: nobody there',
    clientBackPressured: 'Refused: back pressure',
    bandsCrossed: 'Crossed, not quoted',
    bandsMissing: 'Not offered, not quoted',
    emptyQuotes: 'Empty quotes sent',
    tooSmall: 'Too small to price',
    notOwned: 'Other shards’ pairs',
    withdrawn: 'Prices withdrawn',
    configForwarded: 'Settings changed',
    configMalformed: 'Settings refused: malformed',
    configRefused: 'Settings refused: out of limits',
    configRingFull: 'Settings that must be sent again',
};
const counterName = (label) => COUNTER_NAMES[label]
    ?? label.charAt(0).toUpperCase() + label.slice(1).replace(/([A-Z])/g, (letter) => ' ' + letter.toLowerCase());

/** Always on the card, even at 0. Others join them once they have counted anything. */
const ALWAYS_SHOWN = {
    'feed-handler': ['received', 'published', 'ticksMissed'],
    engine: ['received', 'booksRefused'],
};
/**
 * Never on the card. `accepted` says nothing that `received` and the refusals do not, what a tier is sent has a table of
 * its own, and the settings are repeated every second whether or not anything changed.
 */
const NOT_ON_CARD = new Set(['accepted', 'booksTaken', 'configReceived', 'configNotNewer']);

const model = new Model();
let selected = null;
/** Until someone picks a stage we show tick-to-quote, or the feed handler while there is no engine. */
let picked = false;
let summaryWindow = 'lastTenSeconds';

readColours();
const links = {
    vendor: makeLink('link-vendor', 'ticks'),
    feed: makeLink('link-feed', 'quotes'),
    clients: makeLink('link-clients', 'client quotes'),
    requests: makeLink('link-requests', 'requests'),
};
const stagesChart = new StagesChart($('stages-chart'), pick);
const histogram = new Histogram($('histogram'));
const historyChart = new HistoryChart($('history'));

// Served by the observation service, the events are next door. From anywhere else: ?events=http://localhost:8082/events
const eventsUrl = new URLSearchParams(location.search).get('events') ?? 'events';
const stream = new Stream(eventsUrl, (message) => {
    if (model.ingest(message)) {
        redraw();
    }
}, drawStatus);

let redrawPending = false;

/** At most once a frame, and not at all while the tab is hidden. */
function redraw() {
    if (!redrawPending) {
        redrawPending = true;
        requestAnimationFrame(() => {
            redrawPending = false;
            draw();
        });
    }
}

function draw() {
    if (model.time === 0) {
        return;
    }
    if (!picked) {
        const usual = ['total.tick-to-quote', 'feed.total'].map((key) => model.stages.find((stage) => stage.key === key)).find(Boolean);
        selected = usual ? stageId(usual) : selected;
    }
    drawProblems();
    drawPipeline();
    drawInstances();
    drawStagePicker();
    drawStages();
    drawSelected();
    drawNumbers();
    drawCounters();
}

function pick(id) {
    selected = id;
    picked = true;
    draw();
}

function drawStatus() {
    const age = stream.lastMessageAt === null ? null : Math.round((Date.now() - stream.lastMessageAt) / 1000);
    const [level, text] = {
        connecting: ['warning', 'Waiting for the observation service'],
        live: ['good', 'Live'],
        stalled: ['critical', `No message for ${age} s. This is the last one`],
        disconnected: ['critical', `Disconnected. Retrying. Last message ${age} s ago`],
    }[stream.state];
    if ($('status').textContent !== text) {
        $('status').replaceChildren(el('span', `mark ${level}`), text);
    }
    document.body.classList.toggle('waiting', stream.lastMessageAt === null);
    document.body.classList.toggle('stale', stream.state !== 'live');
}

function drawProblems() {
    const items = model.problems(instanceProblems(model));
    const key = JSON.stringify(items);
    if ($('problems').dataset.key !== key) {
        $('problems').dataset.key = key;
        $('problems').replaceChildren(...items.map(({ level, text }) => el('li', level, el('span', `mark ${level}`), text)));
    }
}

// --- The pipeline

function makeLink(id, name) {
    const value = el('div', 'value', '–');
    const spark = el('div', 'spark');
    $(id).append(value, el('div', 'name', name), el('div', 'arrow'), spark);
    return { value, chart: new Sparkline(spark) };
}

function drawPipeline() {
    const flow = model.flow();
    for (const [key, link] of Object.entries(links)) {
        link.value.textContent = rate(flow[key]);
        link.chart.draw(model.history.map((entry) => [entry.time, entry.flow[key]]), model);
    }
    $('node-vendor').replaceChildren(el('h2', '', 'Vendor'), el('p', 'state', 'Simulated. Seen only through the feed handler.'));
    $('node-clients').replaceChildren(el('h2', '', 'Clients'), el('p', 'state', 'Not observed. Counted as the engine sends.'));
    drawProcesses($('node-feed'), 'feed-handler', 'Feed handler');
    drawProcesses($('node-engine'), 'engine', 'Engine');
}

function drawProcesses(node, kind, title) {
    const processes = model.ofKind(kind);
    node.classList.toggle('missing', processes.length === 0);
    node.replaceChildren(...processes.length === 0
        ? [el('h2', '', title), el('p', 'state', el('span', 'mark warning'), 'Not heard from yet')]
        : processes.map(processCard));
}

function processCard(process) {
    const states = {
        live: ['good', 'Reporting'],
        silent: ['critical', `Silent for ${Math.round(process.silentMillis / 1000)} s. Last known totals:`],
        gone: ['critical', 'No longer reported. Last known totals:'],
    };
    const [level, text] = states[process.state];
    const card = el('div', `process ${process.state === 'live' ? '' : 'silent'}`,
        el('h2', '', process.name), el('p', 'state', el('span', `mark ${level}`), text));
    const always = ALWAYS_SHOWN[process.kind] ?? [];
    const list = el('dl', '', el('dt', 'head'), el('dd', 'head', 'now'), el('dd', 'head', 'total'));
    const row = (name, perSecond, total, mark, loud) => list.append(
        el('dt', '', ...mark ? [el('span', `mark ${mark}`)] : [], name), el('dd', '', perSecond), el('dd', loud ? 'total loud' : 'total', total));
    for (const label of always.filter((each) => each in process.counters)) {
        counterRow(label);
    }
    for (const label of Object.keys(process.counters)) {
        if (!always.includes(label) && process.counters[label] > 0 && !NOT_ON_CARD.has(label) && !isPerTier(label)) {
            counterRow(label);
        }
    }
    if (process.lostRecords > 0) {
        row('Timing records lost', '', count(process.lostRecords), 'warning', true);
    }
    card.append(list);
    const tiers = model.tiers(process);
    if (tiers.length > 0) {
        card.append(tierTable(process, tiers));
    }
    return card;

    function counterRow(label) {
        const total = process.counters[label];
        row(counterName(label), rate(process.rates[label]), count(total),
            isTrouble(label) && process.rates[label] > 0 ? 'warning' : '', isTrouble(label) && total > 0);
    }
}

// --- The RFQ instances

function drawInstances() {
    const { level, text } = overview(model);
    $('rfq-state').replaceChildren(el('span', `mark ${level}`), text);
    const all = instances(model, summaryWindow);
    $('rfq-instances').replaceChildren(...all.length > 0 ? all.map(instanceCard)
        : [el('div', 'node missing', el('h2', '', 'RFQ instance'), el('p', 'state', 'Nothing to show. The prices above do not need one.'))]);
}

function instanceCard(instance) {
    const [level, text] = instance.state;
    const table = (head, rows) => el('table', 'tiers', el('thead', '', tableRow('th', '', ...head)), el('tbody', '', ...rows));
    const answered = instance.requests.now > 0 ? (now) => `${(100 * now / instance.requests.now).toFixed(1)}%` : () => '–';
    const loss = ({ label, name, now, total }) => {
        const row = tableRow('td', total > 0 ? 'loud' : '', name, rate(now), count(total));
        if (now > 0 || label === 'lostRecords') {
            row.firstChild.prepend(el('span', 'mark warning'));
        }
        return row;
    };
    const stage = ({ name, summary }) => el('tr', '', el('th', '', name),
        ...PERCENTILES.filter(([key]) => key !== 'p90').map(([key, , percentile]) => percentileCell(summary, key, percentile)));
    return el('div', `node process ${instance.live ? '' : 'silent'}`,
        el('h2', '', instance.name), el('p', 'state', el('span', `mark ${level}`), text),
        el('dl', '', el('dt', '', 'Requests'), el('dd', '', rate(instance.requests.now)), el('dd', 'total', count(instance.requests.total)),
            el('dt', '', 'Connections'), el('dd', '', count(instance.sessions)), el('dd'),
            ...instance.threads.flatMap(({ name, share }) => [el('dt', '', name), el('dd', '', share == null ? '–' : `${(100 * share).toFixed(1)}%`), el('dd')])),
        el('div', 'rfq-tables',
            table(['Answers', 'now', 'share', 'total'],
                instance.answers.map(({ name, now, total }) => tableRow('td', '', name, rate(now), now == null ? '–' : answered(now), count(total)))),
            el('div', '', table(['Lost or refused', 'now', 'total'], instance.losses.map(loss)),
                table([summaryWindow === 'lastSecond' ? 'Last second' : 'Last 10 s', 'p50', 'p99', 'p99.9'], instance.stages.map(stage)))));
}

const tableRow = (tag, className, name, ...cells) => el('tr', className, el('th', '', name), ...cells.map((text) => el(tag, '', text)));

/** What each client tier is sent, held and let through early, a second. */
function tierTable(process, tiers) {
    const perSecond = (value) => rate(value).replace('/s', '');
    const ticks = model.ticksPerClientQuote(process);
    const total = (key) => perSecond(sum(tiers.map((tier) => tier[key])));
    const table = el('table', 'tiers',
        el('thead', '', tableRow('th', '', 'A second', 'Quotes', 'Breakouts', 'Held')),
        el('tbody', '', ...tiers.map((tier) => tableRow('td', '', tier.name, perSecond(tier.sent), perSecond(tier.breakouts), perSecond(tier.held))),
            tableRow('td', 'sum', 'All clients', total('sent'), total('breakouts'), total('held'))));
    return el('div', '', table, el('p', 'state', ticks === null ? 'Ticks per client quote: –' : `${ticks.toFixed(1)} ticks per client quote`));
}

// --- The stages

/** The stages by process, with what spans processes last. Headings have no id. */
function stageRows() {
    const groups = new Map();
    const endToEnd = [];
    for (const stage of model.stages) {
        const row = {
            id: stageId(stage), label: stage.label, live: model.isLive(stage.process), stage, summary: stage[summaryWindow],
        };
        if (stage.key.startsWith('total.')) {
            const several = model.ofKind('engine').length > 1;
            endToEnd.push({ ...row, label: several ? `${stage.label}, ${stage.process}` : stage.label });
        } else {
            groups.set(stage.process, [...groups.get(stage.process) ?? [], row]);
        }
    }
    const rows = [];
    for (const [name, stages] of groups) {
        rows.push({ heading: model.isLive(name) ? name : `${name}: not reporting` }, ...stages);
    }
    return endToEnd.length === 0 ? rows : [...rows, { heading: 'End to end' }, ...endToEnd];
}

function drawStagePicker() {
    const rows = stageRows();
    const key = rows.map((row) => row.id ?? row.heading).join();
    if ($('stage').dataset.key !== key) {
        $('stage').dataset.key = key;
        const groups = [];
        for (const row of rows) {
            if (row.heading) {
                const group = el('optgroup');
                group.label = row.heading;
                groups.push(group);
            } else {
                const option = el('option', '', row.label);
                option.value = row.id;
                groups.at(-1).append(option);
            }
        }
        $('stage').replaceChildren(...groups);
    }
    $('stage').value = selected;
}

function drawStages() {
    stagesChart.draw(stageRows(), selected);
}

function drawSelected() {
    const stage = model.stage(selected);
    $('stage-title').textContent = stage ? stage.label : 'No stage reported yet';
    const live = stage && model.isLive(stage.process);
    const summary = live ? stage[summaryWindow] : null;
    $('stage-note').textContent = stage ? stageNote(stage, summary) : '';
    const windowName = summaryWindow === 'lastSecond' ? 'last second' : 'last 10 s';
    $('tiles').replaceChildren(
        tile('mean', summary, 'mean', null, windowName),
        ...PERCENTILES.filter(([key]) => key !== 'p90').map(([key, name, percentile]) => tile(name, summary, key, percentile, windowName)),
        ...TAIL.map(([key, name, percentile]) => tile(name, stage?.sinceStart, key, percentile, 'since start')));

    const range = stage ? bucketRange(model, selected) : null;
    const seconds = summaryWindow === 'lastSecond' ? 1 : 10;
    const buckets = live ? model.bucketsOver(selected, seconds) : [];
    $('histogram-note').textContent = live ? `samples in the ${windowName}, ${count(buckets.reduce((a, b) => a + b, 0))} in all` : '';
    histogram.draw(model.bounds, buckets, range, summary?.count > 0
        ? PERCENTILES.filter(([key]) => key !== 'p90').map(([key, name]) => ({ name, nanos: summary[key] })) : []);
    historyChart.draw(model, selected, range);
}

function stageNote(stage, summary) {
    if (!summary) {
        return `${stage.process} is not reporting.`;
    }
    if (summary.count > 0 && summary.mean < 2 * CLOCK_STEP_NANOS) {
        return `This is near one step of the clock (${CLOCK_STEP_NANOS} ns), so the percentiles jump between steps. Read the mean.`;
    }
    return {
        'engine.throttle-hold': 'Waiting on purpose: from the first change a tier was not sent yet to its turn. Set by its interval, '
            + 'so it says nothing about speed. Prices and breakouts sent at once are not in it.',
        'total.tick-to-quote': 'From the feed handler reading the newest tick in a price to the quote leaving for the client. '
            + 'Only prices that were not held, and breakouts sent at once.',
        'rfq.hop': 'From the engine sending a price to this instance storing it.',
        'rfq.shelf': 'Not slow, but up to an interval by design: how long the best price in an answer had been here when somebody asked.',
        'rfq.answer': 'From starting on a request to sending its answer. What a request waited before that is not in it.',
        'total.oldest-quote': 'The same for the oldest tick waiting in that price. It shows what conflation hides.',
    }[stage.key] ?? `Measured in ${stage.process}.`;
}

function tile(name, summary, key, percentile, windowName) {
    const known = summary?.count > 0;
    let note = windowName;
    let few = false;
    if (known && percentile !== null) {
        few = !enoughSamples(summary.count, percentile);
        if (few) {
            const needed = Math.round(MIN_SAMPLES_BEYOND / (1 - percentile / 100));
            note = `${windowName}. Too few samples: ${count(summary.count)} of ${count(needed)}`;
        } else if (percentile > 99.9) {
            note = `${windowName}, ${count(summary.count)} samples`;
        }
    }
    return el('div', `tile ${few ? 'few' : ''}`, el('div', 'name', name), el('div', 'value', known ? duration(summary[key]) : '–'),
        el('div', 'note', known ? note : `${windowName}: no samples`));
}

// --- The tables

function drawNumbers() {
    const windowName = $('window').selectedOptions[0].textContent;
    const groupHead = (text, span) => {
        const cell = el('th', 'split', text.charAt(0).toUpperCase() + text.slice(1));
        cell.colSpan = span;
        return cell;
    };
    const names = (columns) => columns.map((name, i) => el('th', i === 0 ? 'split' : '', name));
    const head = el('thead', '',
        el('tr', '', el('th', '', 'Stage'), groupHead(windowName, 7), groupHead('since start', 4)),
        el('tr', '', el('th'), ...names(['samples', 'mean', ...PERCENTILES.map((each) => each[1]), 'max']),
            ...names(['samples', ...TAIL.map((each) => each[1]), 'max'])));
    const body = el('tbody');
    for (const row of stageRows()) {
        if (row.heading) {
            const cell = el('th', '', row.heading);
            cell.colSpan = 12;
            body.append(el('tr', 'group', cell));
            continue;
        }
        const now = row.live && row.summary.count > 0 ? row.summary : null;
        const all = row.stage.sinceStart.count > 0 ? row.stage.sinceStart : null;
        body.append(el('tr', '', el('th', '', row.label),
            el('td', 'split', now ? count(now.count) : row.live ? 'none' : '–'),
            el('td', now?.mean < 2 * CLOCK_STEP_NANOS ? 'best' : '', duration(now?.mean)),
            ...PERCENTILES.map(([key, , percentile]) => percentileCell(now, key, percentile)),
            el('td', '', duration(now?.max)),
            el('td', 'split', count(all?.count)),
            ...TAIL.map(([key, , percentile]) => percentileCell(all, key, percentile)),
            el('td', '', duration(all?.max))));
    }
    $('numbers').replaceChildren(head, body);
}

function percentileCell(summary, key, percentile) {
    const few = summary && !enoughSamples(summary.count, percentile);
    const cell = el('td', few ? 'few' : '', duration(summary?.[key]));
    if (few) {
        cell.title = `Only about ${count(samplesBeyond(summary.count, percentile))} samples are beyond this`;
    }
    return cell;
}

function drawCounters() {
    const body = el('tbody');
    for (const process of model.processes.values()) {
        const heading = el('th', '', process.name);
        heading.colSpan = 3;
        body.append(el('tr', 'group', heading));
        for (const [label, total] of Object.entries(process.counters)) {
            body.append(el('tr', '', el('th', '', label), el('td', '', rate(process.rates[label])), el('td', '', total.toLocaleString('en'))));
        }
        body.append(el('tr', '', el('th', '', 'timing records lost'), el('td'), el('td', '', process.lostRecords.toLocaleString('en'))));
    }
    $('counters').replaceChildren(el('thead', '', el('tr', '', el('th', '', 'Counter'), el('th', '', 'now'), el('th', '', 'total'))), body);
}

function drawLegend() {
    $('heat-legend').replaceChildren('few ', ...Array.from({ length: 7 }, () => el('i')), ' many');
    const key = (name, text) => {
        const dot = el('i');
        dot.style.background = `var(--${name})`;
        return el('span', '', dot, text);
    };
    $('stages-legend').replaceChildren(key('p50', 'p50'), key('p99', 'p99'), key('p999', 'p99.9'),
        el('span', '', el('i', 'hollow'), 'too few samples'), el('span', '', el('i', 'mean'), 'mean, for the shortest'),
        el('span', '', 'shaded: under one clock step, 42 ns'));
}

// --- The controls

$('stage').addEventListener('change', (event) => pick(event.target.value));
$('window').addEventListener('change', (event) => {
    summaryWindow = event.target.value;
    draw();
});
$('theme').addEventListener('change', recolour);
matchMedia('(prefers-color-scheme: dark)').addEventListener('change', recolour);

function recolour() {
    readColours();
    draw();
}

drawLegend();
drawStatus();

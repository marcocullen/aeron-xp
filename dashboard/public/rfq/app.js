import { $, el } from '../page.js';
import { count, duration } from '../format.js';
import { age, keyOf, placeOf, row } from './answer.js';
import { Asker, elapsed, instant, postTo, summary } from './asker.js';
import { RoundTripChart } from './chart.js';
import { headline } from './headline.js';
import { journeyOf, percent, roundTrip, roundTripInWords, shares } from './parts.js';
import { ANYTHING, baseCurrencies, idIn, ofBase, ofPair, question, read } from './request.js';

const CLIENTS = '../clients';
const TYPING_MILLIS = 150;
const LOOK_AGAIN_MILLIS = 5000;
/** Until the first clients are there. */
const LOOK_SOON_MILLIS = 1000;
/** Fast enough to see an age move by tenths. */
const AGE_MILLIS = 100;
const FIELDS = ['client', 'side', 'amount', 'about', 'spread', 'count'];

/** As the gateway gave it. Kept when a search does not find it. */
let client = null;
let found = null;
let reachable = null;
/** The match whose way is shown, by `keyOf`. It stays when asking again. Null for the best one. */
let picked = null;
let problems = {};

/** Only if it is different, so that nothing is read out twice and no selection is lost. */
function write(element, text) {
    if (element.textContent !== text) {
        element.textContent = text;
    }
}

const asker = new Asker(postTo('../quotes'), redraw);
const chart = new RoundTripChart($('history'));

// --- Who to ask as

async function load(text) {
    const response = await fetch(`${CLIENTS}?${new URLSearchParams({ find: text })}`, { signal: AbortSignal.timeout(3000) });
    if (!response.ok) {
        throw new Error(`${response.status}`);
    }
    const answer = await response.json();
    // A name may be empty, and then the id has to do.
    return { ...answer, clients: answer.clients.map((each) => ({ ...each, name: each.name.trim() || `Client ${each.id}` })) };
}

let searches = 0;
let lookAgain;
async function search() {
    const number = ++searches;
    clearTimeout(lookAgain);
    let answer = null;
    try {
        answer = await load($('find').value);
        if (client === null && answer.total > 0) {
            // It may not be among the first, so it is asked for by its id. If there is no such client, nobody is picked in its place.
            const wanted = idIn(location.hash);
            const named = wanted === null ? answer.clients[0]
                : (await load(String(wanted))).clients.find(({ id }) => id === wanted);
            // Unless one was picked by hand in the meantime.
            client ??= named ?? null;
        }
    } catch {
        // Not there. The status says so, and we look again.
    }
    if (number !== searches) {
        return;
    }
    reachable = answer !== null;
    if (answer) {
        found = answer;
        drawClients();
        drawPairs();
        redraw();
    }
    drawStatus();
    if (!document.hidden) {
        lookAgain = setTimeout(search, found?.total > 0 ? LOOK_AGAIN_MILLIS : LOOK_SOON_MILLIS);
    }
}

const tierOf = ({ tier }) => found.tiers.find(({ id }) => id === tier)?.label ?? `Tier ${tier}`;

function drawClients() {
    const list = $('client');
    const key = JSON.stringify(found.clients);
    if (list.dataset.key !== key) {
        list.dataset.key = key;
        list.replaceChildren(...found.clients.map((each) => {
            const option = el('option', '', `${each.id}  ${each.name}`);
            option.value = each.id;
            return option;
        }));
    }
    list.value = client?.id ?? '';
    const shown = found.clients.length;
    const more = found.total === 0 ? 'None heard of yet' : found.matched === 0 ? 'None found'
        : shown < found.matched ? `First ${shown} of ${count(found.matched)}` : `${found.matched} of ${count(found.total)}`;
    const wanted = idIn(location.hash);
    const who = client ? `As ${client.name}, ${tierOf(client)}` : found.total > 0 && wanted !== null ? `There is no client ${wanted}. Pick one` : null;
    $('client-note').replaceChildren(...who ? [el('b', '', who)] : [], `${more}.`);
}

function drawPairs() {
    const list = $('about');
    const key = JSON.stringify(found.pairs);
    if (list.dataset.key === key) {
        return;
    }
    list.dataset.key = key;
    const before = list.value;
    const option = (value, text) => {
        const element = el('option', '', text);
        element.value = value;
        return element;
    };
    const group = (label, ...options) => {
        const element = el('optgroup', '', ...options);
        element.label = label;
        return element;
    };
    const currencies = baseCurrencies(found.pairs);
    list.replaceChildren(option(ANYTHING, 'Any pair'),
        group('All pairs with base currency', ...currencies.map((each) => option(ofBase(each), `${each} against anything`))),
        group('One pair', ...found.pairs.map(({ symbol }) => option(ofPair(symbol), symbol))));
    list.value = before || ofBase(currencies[0]);
}

let typing;
$('find').addEventListener('input', () => {
    clearTimeout(typing);
    typing = setTimeout(search, TYPING_MILLIS);
});
$('find').addEventListener('keydown', (event) => {
    if (event.key === 'ArrowDown' && found?.clients.length > 0) {
        event.preventDefault();
        if ($('client').selectedIndex < 0) {
            choose(found.clients[0].id);
        }
        $('client').focus();
    }
});

function choose(id) {
    client = found.clients.find((each) => each.id === id) ?? client;
    history.replaceState(null, '', `#${client.id}`);
    drawClients();
    redraw();
}
$('client').addEventListener('change', () => choose(Number($('client').value)));

// --- Asking

/** As from `read`. */
const readForm = () => read({
    client, side: $('form').elements.side.value,
    about: $('about').value || ANYTHING, amount: $('amount').value, spread: $('spread').value, count: $('count').value,
});

/** The question as the form has it now, or null. What is wrong with it is shown next to the field. */
function current() {
    const { request, problems: wrong } = readForm();
    problems = wrong;
    drawProblems();
    return Object.keys(wrong).length > 0 ? null : { request, text: question(request, client.name) };
}

function drawProblems() {
    for (const field of FIELDS) {
        write($(`${field}-problem`), problems[field] ?? '');
        const input = $(field);
        input?.classList.toggle('wrong', field in problems);
        input?.setAttribute('aria-invalid', String(field in problems));
    }
}

// The answer on the page may not be to what the form says now.
$('form').addEventListener('input', redraw);
$('form').addEventListener('submit', (event) => {
    event.preventDefault();
    const asking = current();
    if (asking) {
        asker.ask(asking);
    } else {
        $(FIELDS.find((field) => field in problems))?.focus();
    }
});
$('keep').addEventListener('click', () => {
    if (asker.keeping) {
        asker.stop();
    } else if (current()) {
        asker.keep(current);
    } else {
        $(FIELDS.find((field) => field in problems))?.focus();
    }
});

// --- Drawing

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

let drawn = null;

function draw() {
    const { shown } = asker;
    if (shown && shown !== drawn) {
        drawn = shown;
        if (shown.outcome.kind === 'DOWN') {
            reachable = false;
        } else if (shown.outcome.kind !== 'STRANGE') {
            reachable = true;
        }
        // Those of an earlier question are not about what is in the fields now.
        if (Object.keys(shown.outcome.problems).length > 0 && !headlineNow().earlier) {
            problems = shown.outcome.problems;
            drawProblems();
        }
        drawMatches();
        drawTrip();
        chart.draw(asker.history);
    }
    drawAnswer();
    drawAges();
    drawWay();
    drawStatus();
    $('keep').classList.toggle('on', asker.keeping);
    write($('keep'), asker.keeping ? 'Stop asking' : 'Keep asking');
    drawHistoryWords();
}

function drawStatus() {
    const [level, text] = reachable === null ? ['warning', 'Looking for the gateway']
        : !reachable ? ['critical', 'The gateway cannot be reached']
            : found?.total > 0 ? ['good', `Gateway ready, ${count(found.total)} clients`]
                : ['warning', 'Waiting to hear of the clients from the control service'];
    if ($('status').textContent !== text) {
        $('status').replaceChildren(el('span', `mark ${level}`), text);
    }
}

const headlineNow = () => headline(asker, readForm().request, asker.isLate());

function drawAnswer() {
    const { earlier, asked, level, title, text, answer } = headlineNow();
    $('results').classList.toggle('earlier', earlier);
    write($('asked'), asked);
    $('answer-mark').className = `mark ${level}`;
    write($('answer-title'), title);
    write($('answer-text'), text);
    $('matches-box').hidden = !answer?.matches.length;
    write($('answer-from'), answer ? `From instance ${answer.instance}${answer.attempts > 1 ? ', asked second: the first one could not answer' : ''}.${
        answer.matches.length > 0 ? ' Indicative: nothing can be dealt on it.' : ''}` : '');
}

/**
 * The rows of the table. They are kept and only what is in them changes, or a click would miss a row that is replaced under the mouse,
 * and the focus would be lost with it.
 */
const rows = [];

function newRow() {
    const name = el('button');
    name.type = 'button';
    name.title = 'Show the way of this price from the vendor';
    const head = el('th', '', name);
    head.scope = 'row';
    const price = () => el('td', 'price', el('span'), el('b'), el('span'));
    const line = {
        name, bid: price(), ask: price(), amount: el('td'), spread: el('td'), spreadBps: el('td'),
        mark: el('span', 'mark'), much: el('span', 'much'), words: el('span', 'words sub'),
    };
    line.element = el('tr', '', head, line.bid, line.ask, line.amount, line.spread, line.spreadBps,
        el('td', 'age', line.mark, line.much, ' ', line.words));
    line.element.addEventListener('click', () => {
        picked = line.key;
        redraw();
    });
    return line;
}

function drawMatches() {
    const { question: { request }, outcome: { answer } } = asker.shown;
    const matches = answer?.matches ?? [];
    const body = $('matches').tBodies[0];
    while (rows.length < matches.length) {
        rows.push(newRow());
        body.append(rows.at(-1).element);
    }
    while (rows.length > Math.max(1, matches.length)) {
        const { element } = rows.pop();
        if (element.contains(document.activeElement)) {
            rows.at(-1).name.focus({ preventScroll: true });
        }
        element.remove();
    }
    matches.forEach((match, i) => {
        const shown = row(match, request.side);
        // What can be read in the row, and not what a newer answer has there.
        rows[i].key = keyOf(match);
        for (const side of ['bid', 'ask']) {
            rows[i][side].className = `price${shown.asked.includes(side) ? ' asked' : ''}`;
            const { big, pips, tenth } = shown[side];
            [big, pips, tenth].forEach((text, part) => write(rows[i][side].children[part], text));
        }
        write(rows[i].name, shown.pair);
        for (const name of ['amount', 'spread', 'spreadBps']) {
            write(rows[i][name], shown[name]);
        }
    });
    const asked = request.side === 'TWO_WAY' ? ['bid', 'ask'] : request.side === 'BUY' ? ['ask'] : ['bid'];
    const words = { bid: 'Bid', ask: 'Ask' };
    for (const side of ['bid', 'ask']) {
        $(`${side}-head`).classList.toggle('asked', asked.includes(side));
        write($(`${side}-head`), request.side === 'TWO_WAY' || !asked.includes(side) ? words[side] : `${words[side]}, the client ${side === 'bid' ? 'gets' : 'pays'}`);
    }
}

/** Runs all the time, as a price gets older also when nobody asks. */
function drawAges() {
    const { asked, outcome } = asker.shown ?? {};
    const matches = outcome?.answer?.matches ?? [];
    const since = matches.length > 0 ? elapsed(asked, instant()) : 0;
    const place = placeOf(picked, matches);
    matches.forEach((match, i) => {
        // An answer may be here before its rows are.
        const line = rows[i];
        if (!line) {
            return;
        }
        const { state, level, words, text } = age(match.ageNanos, outcome.answer.gatewayNanos, since);
        line.element.className = `${state}${i === place ? ' picked' : ''}`;
        line.name.setAttribute('aria-pressed', String(i === place));
        line.mark.className = `mark ${level}`;
        write(line.words, words);
        write(line.much, text);
    });
}

/** Segments are kept in the order of the parts, each with its time as a tooltip. */
function bar(element, parts, className) {
    const widths = shares(parts);
    element.replaceChildren(...parts.map((part, i) => {
        const segment = el('i', className(part));
        segment.style.flex = `${Math.max(widths[i], 0.001)} 1 0`;
        segment.title = `${part.label}: ${duration(part.nanos)}`;
        return segment;
    }));
}

function partsTable(table, parts, className) {
    table.tBodies[0].replaceChildren(...parts.map((part) => {
        const head = el('th', '', ...part.sum ? [] : [el('i', className(part))], part.label);
        head.scope = 'row';
        return el('tr', part.sum ? 'sum' : '', head, el('td', '', duration(part.nanos)), el('td', 'about', part.about));
    }));
}

function drawTrip() {
    const { wholeNanos, outcome } = asker.shown;
    // Without an answer we have no times of the gateway's to tell the parts apart.
    const trip = outcome.answer ? roundTrip(wholeNanos, outcome.answer) : null;
    $('trip-empty').hidden = trip !== null;
    $('trip-bar').hidden = trip === null;
    $('trip-parts').hidden = trip === null;
    write($('trip-whole'), duration(trip?.whole ?? wholeNanos));
    $('trip-words').hidden = trip === null;
    write($('trip-words'), trip ? roundTripInWords(trip) : '');
    write($('trip-empty'), 'No instance answered, so this is only how long this page waited.');
    if (trip) {
        bar($('trip-bar'), trip.parts, ({ id }) => `part-${id}`);
        partsTable($('trip-parts'), trip.parts, ({ id }) => `part-${id}`);
    }
}

let wayDrawn = null;

function drawWay() {
    const matches = asker.shown?.outcome.answer?.matches ?? [];
    const match = matches[placeOf(picked, matches)] ?? null;
    if (wayDrawn !== null && wayDrawn === match) {
        return;
    }
    wayDrawn = match;
    const way = journeyOf(match?.journey);
    for (const id of ['way-bars', 'way-parts', 'way-words']) {
        $(id).hidden = way === null;
    }
    $('way-empty').hidden = way !== null;
    write($('way-whole'), way ? duration(way.whole) : '');
    write($('way-empty'), match ? 'The machines on the way do not share one clock, so nobody can say how long each part took. The age above needs no such clock.'
        : 'How old the market in a price is, and where that time went. It takes a price to show it.');
    if (!way) {
        return;
    }
    write($('way-words'), `The market in this ${match.pair} price was ${duration(way.whole)} old when the gateway had it. Of that, ${
        percent(way.waits / way.whole)} is waiting that we chose. The system itself took ${duration(way.flight)}.`);
    const className = ({ wait }) => (wait ? 'part-wait' : '');
    bar($('way-bar'), way.parts, className);
    const flying = way.parts.filter(({ wait }) => !wait);
    bar($('flight-bar'), flying, className);
    $('way-scale').replaceChildren(el('span', '', 'All of it, to scale. Striped is waiting'), el('span', '', duration(way.whole)));
    $('flight-scale').replaceChildren(el('span', '', 'The flight only, enlarged'), el('span', '', duration(way.flight)));
    partsTable($('way-parts'), [...way.parts,
        { sum: true, label: 'The two waits', nanos: way.waits, about: 'chosen, not slow' },
        { sum: true, label: 'Flight, without them', nanos: way.flight, about: 'what the system itself costs' }], className);
}

function drawHistoryWords() {
    const figures = summary(asker.history);
    const pair = (each) => `${duration(each.middle)} in the middle, ${duration(each.slowest)} at most`;
    write($('history-words'), figures === null || figures.asked < 2 ? 'Keep asking draws each round trip, four a second.'
        : [`${count(figures.asked)} asked${figures.unanswered > 0 ? `, ${count(figures.unanswered)} not answered` : ''}.`,
            figures.whole && `This page: ${pair(figures.whole)}. Over Aeron: ${pair(figures.aeron)}.`].filter(Boolean).join(' '));
    $('history').hidden = figures === null;
    $('history-legend').hidden = figures === null;
}

// --- Start

$('count').replaceChildren(...Array.from({ length: 10 }, (_, i) => el('option', '', String(i + 1))));
$('count').value = '3';
setInterval(() => {
    drawAges();
    if (asker.waiting) {
        drawAnswer();
    }
}, AGE_MILLIS);
document.addEventListener('visibilitychange', () => {
    asker.pause(document.hidden);
    if (!document.hidden) {
        search();
    }
});
// The drawing has its colours from the page.
new MutationObserver(() => chart.draw(asker.history)).observe(document.documentElement, { attributeFilter: ['data-theme'] });
matchMedia('(prefers-color-scheme: dark)').addEventListener('change', () => chart.draw(asker.history));
window.addEventListener('hashchange', () => {
    client = null;
    search();
});
draw();
search();

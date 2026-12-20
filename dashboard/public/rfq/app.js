import { $, el } from '../page.js';
import { count, duration } from '../format.js';
import { age, row } from './answer.js';
import { Asker, postTo, summary } from './asker.js';
import { RoundTripChart } from './chart.js';
import { journeyOf, percent, roundTrip, roundTripInWords, shares } from './parts.js';
import { ANYTHING, baseCurrencies, ofBase, ofPair, question, read } from './request.js';

const CLIENTS = '../clients';
const TYPING_MILLIS = 150;
const LOOK_AGAIN_MILLIS = 5000;
/** Until the first clients are there. */
const LOOK_SOON_MILLIS = 1000;
/** Fast enough to see an age move by tenths. */
const AGE_MILLIS = 100;
/** Before this nobody needs to be told that we are waiting. */
const PATIENCE_MILLIS = 300;
const FIELDS = ['client', 'side', 'amount', 'about', 'spread', 'count'];

/** As the gateway gave it. Kept when a search does not find it. */
let client = null;
let found = null;
let reachable = null;
/** The place of the match whose way is shown. It stays when asking again. */
let picked = 0;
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

/** The client in the address, as on the desk's page: /rfq/#2. */
const inAddress = () => Number(location.hash.slice(1)) || 1;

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
            // It may not be among the first, so it is asked for by its id.
            const wanted = inAddress();
            const there = (list) => list.clients.find(({ id }) => id === wanted);
            client = there(answer) ?? there(await load(String(wanted))) ?? answer.clients[0] ?? null;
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
    }
    drawStatus();
    lookAgain = setTimeout(search, found?.total > 0 ? LOOK_AGAIN_MILLIS : LOOK_SOON_MILLIS);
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
    $('client-note').replaceChildren(...client ? [el('b', '', `As ${client.name}, ${tierOf(client)}`)] : [], `${more}.`);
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
}
$('client').addEventListener('change', () => choose(Number($('client').value)));

// --- Asking

/** The question as the form has it now, or null. What is wrong with it is shown next to the field. */
function current() {
    const form = {
        client, side: $('form').elements.side.value,
        about: $('about').value || ANYTHING, amount: $('amount').value, spread: $('spread').value, count: $('count').value,
    };
    const { request, problems: wrong } = read(form);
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
        if (Object.keys(shown.outcome.problems).length > 0) {
            problems = shown.outcome.problems;
            drawProblems();
        }
        picked = Math.min(picked, Math.max(0, (shown.outcome.answer?.matches.length ?? 1) - 1));
        drawMatches();
        drawTrip();
        chart.draw(asker.history);
    }
    drawAnswer();
    drawWay();
    drawStatus();
    $('keep').setAttribute('aria-pressed', String(asker.keeping));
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

let askedAt = null;

function drawAnswer() {
    const { shown, waiting } = asker;
    askedAt = waiting ? askedAt ?? performance.now() : null;
    const late = waiting && performance.now() - askedAt > PATIENCE_MILLIS;
    const { level, title, text } = late ? { level: 'info', title: 'Waiting for an answer', text: '' }
        : shown ? shown.outcome : { level: '', title: 'Nothing asked yet', text: 'Pick a client and what it wants, and press Ask.' };
    write($('asked'), (late ? waiting : shown?.question)?.text ?? '');
    $('answer-mark').className = `mark ${level}`;
    write($('answer-title'), title);
    write($('answer-text'), text);
    const answer = late ? null : shown?.outcome.answer;
    $('matches-box').hidden = !answer?.matches.length;
    write($('answer-from'), answer ? `From instance ${answer.instance}${answer.attempts > 1 ? ', asked second: the first one had no answer' : ''}.${
        answer.matches.length > 0 ? ' Indicative: nothing can be dealt on it.' : ''}` : '');
}

function drawMatches() {
    const { question: { request }, outcome: { answer } } = asker.shown;
    const matches = answer?.matches ?? [];
    const price = ({ big, pips, tenth }, isAsked) => el('td', `price${isAsked ? ' asked' : ''}`, big, el('b', '', pips), tenth);
    const body = $('matches').tBodies[0];
    const focused = body.contains(document.activeElement);
    body.replaceChildren(...matches.map((match, i) => {
        const { pair, asked, bid, ask, amount, spread, cost } = row(match, request.side);
        const name = el('button', '', pair);
        name.type = 'button';
        name.title = 'Show the way of this price from the vendor';
        const head = el('th', '', name);
        head.scope = 'row';
        const line = el('tr', '', head, price(bid, asked.includes('bid')), price(ask, asked.includes('ask')),
            el('td', '', amount), el('td', '', spread), el('td', '', cost),
            el('td', 'age', el('span', 'mark'), el('span', 'much'), ' ', el('span', 'words sub')));
        line.addEventListener('click', () => {
            picked = i;
            redraw();
        });
        return line;
    }));
    if (focused) {
        body.rows[picked]?.querySelector('button').focus();
    }
    const asked = request.side === 'TWO_WAY' ? ['bid', 'ask'] : request.side === 'BUY' ? ['ask'] : ['bid'];
    const words = { bid: 'Bid', ask: 'Ask' };
    for (const side of ['bid', 'ask']) {
        $(`${side}-head`).classList.toggle('asked', asked.includes(side));
        write($(`${side}-head`), request.side === 'TWO_WAY' || !asked.includes(side) ? words[side] : `${words[side]}, the client ${side === 'bid' ? 'gets' : 'pays'}`);
    }
    drawAges();
}

/** Runs all the time, as a price gets older also when nobody asks. */
function drawAges() {
    const matches = asker.shown?.outcome.answer?.matches ?? [];
    const { wholeNanos = 0, receivedMillis = 0 } = asker.shown ?? {};
    const rows = $('matches').tBodies[0].rows;
    matches.forEach((match, i) => {
        if (!rows[i]) {
            return;
        }
        const browser = Math.max(0, wholeNanos - asker.shown.outcome.answer.gatewayNanos);
        const { state, level, words, text } = age(match.ageNanos, browser, performance.now() - receivedMillis);
        const wanted = `${state}${i === picked ? ' picked' : ''}`;
        if (rows[i].className !== wanted) {
            rows[i].className = wanted;
            rows[i].querySelector('.mark').className = `mark ${level}`;
            write(rows[i].querySelector('.words'), words);
            rows[i].querySelector('button').setAttribute('aria-pressed', String(i === picked));
        }
        write(rows[i].querySelector('.much'), text);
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
    const match = asker.shown?.outcome.answer?.matches[picked] ?? null;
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
// The drawing has its colours from the page.
new MutationObserver(() => chart.draw(asker.history)).observe(document.documentElement, { attributeFilter: ['data-theme'] });
matchMedia('(prefers-color-scheme: dark)').addEventListener('change', () => chart.draw(asker.history));
window.addEventListener('hashchange', () => {
    client = null;
    search();
});
draw();
search();

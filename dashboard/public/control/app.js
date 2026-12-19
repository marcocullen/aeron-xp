import { $, el } from '../page.js';
import { Stream } from '../stream.js';
import { Blotter, write } from './blotter.js';
import { Desk, SLOW_MILLIS } from './desk.js';
import { Sender } from './sender.js';
import { Ticket } from './ticket.js';
import { Tray, listCells, nameCells } from './tray.js';
import { unusual } from './unusual.js';

/** Six missed messages. */
const QUIET_MILLIS = 1500;
const NOTE_MILLIS = 4000;

const desk = new Desk();
/** The pair in the ticket, and the tier in it. Tier 0 is the pair as a whole. */
let selected = null;
let note = null;
let noteUntil = 0;

const sender = new Sender(desk, async (body, answerMillis) => {
    const response = await fetch('../changes', {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
        signal: AbortSignal.timeout(answerMillis),
    });
    // A page from a proxy or an empty answer is not JSON. The status still counts.
    return { status: response.status, body: await response.json().catch(() => null) };
}, async () => (await fetch('../snapshot', { signal: AbortSignal.timeout(1000) })).json());

const stream = new Stream('../events', (message) => {
    const isNew = desk.ingest(message);
    if (isNew) {
        redraw();
    }
    return isNew;
}, redraw, QUIET_MILLIS);

const isLive = () => stream.state === 'live';

const blotter = new Blotter(desk, { select, edit: () => ticket.focus(), pull, resume });
const ticket = new Ticket(desk, {
    select, pull, resume, changed: draw, leave: () => blotter.focus({ ...selected, tier: ticket.tier }), copied: say,
});
const tray = new Tray(desk, {
    changed: draw,
    go: (cell, fieldId) => {
        ticket.field = fieldId;
        select(cell.pair.symbol, cell.tier);
        ticket.focus();
    },
});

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
    const first = selected === null && desk.pairs.length > 0;
    if (first) {
        selected = { symbol: desk.pairs[0].symbol, tier: desk.tiers[0].id };
    }
    drawStatus();
    if (selected === null) {
        return;
    }
    blotter.draw(selected, isLive());
    ticket.draw(selected, isLive());
    tray.draw(isLive(), Date.now() < noteUntil ? note : null);
    $('resume-all').disabled = !isLive() || desk.toResume(desk.cells()).length === 0;
    if (first) {
        // So that the keys work at once.
        blotter.focus(selected);
    }
}

function select(symbol, tier) {
    if (selected.symbol !== symbol || selected.tier !== tier) {
        selected = { symbol, tier };
        draw();
    }
}

function say(text) {
    note = text;
    noteUntil = Date.now() + NOTE_MILLIS;
    draw();
}

// --- What is wrong

function drawStatus() {
    const since = stream.lastMessageAt === null ? '' : new Date(stream.lastMessageAt).toLocaleTimeString('en-GB');
    const [level, text] = {
        connecting: ['warning', 'Waiting for the control service'],
        live: ['good', 'Live'],
        stalled: ['critical', 'Not live'],
        disconnected: ['critical', 'Not live'],
    }[stream.state];
    if ($('status').textContent !== text) {
        $('status').replaceChildren(el('span', `mark ${level}`), text);
    }
    document.body.classList.toggle('waiting', selected === null);
    document.body.classList.toggle('stale', selected !== null && !isLive());
    drawAlarm(since);
}

function drawAlarm(since) {
    const alarms = [];
    const pulls = desk.latePulls();
    if (pulls.length > 0) {
        const trying = pulls.some((cell) => cell.inFlight > 0) ? ' Still trying.' : '';
        alarms.push(`NOT CONFIRMED OFF: ${nameCells(desk, pulls)}. Clients may still have a price.${trying}`);
    }
    if (selected !== null && !isLive()) {
        alarms.push(`NOT LIVE. Nothing heard from the control service since ${since}. These prices are old. `
            + 'Pull still works if it can be reached.');
    } else if (selected !== null) {
        const cells = desk.cells();
        const stale = cells.filter((cell) => desk.isOld(cell));
        if (stale.length > 0) {
            alarms.push(stale.length === cells.length
                ? 'NOTHING HEARD FROM THE ENGINE. Prices are old or missing, and no change is confirmed, on or off.'
                : `Nothing heard lately for ${nameCells(desk, stale)}.`);
        }
        const slow = desk.log.filter((entry) => entry.kind !== 'pull' && entry.state === 'pending'
            && Date.now() - entry.at > SLOW_MILLIS);
        if (slow.length > 0) {
            alarms.push(`Not confirmed by the engine: ${slow.map((entry) => nameCells(desk, [...entry.waiting.keys()])).join('; ')}.`);
        }
    }
    const text = alarms.join(' ');
    const alarm = $('alarm');
    if (alarm.dataset.text !== text) {
        alarm.dataset.text = text;
        alarm.replaceChildren(...text ? [el('span', 'mark critical'), el('span', 'text', text)] : []);
        if (pulls.length > 0) {
            const again = el('button', 'pull', 'Pull again');
            again.addEventListener('click', () => pull(desk.latePulls()));
            alarm.append(again);
        }
    }
    alarm.title = [text, ...listCells(desk, pulls)].join('\n');
    $('notice').classList.toggle('alarmed', text !== '');
}

// --- Sending

/** Asks, and does it on yes. */
function ask(title, lines, yes, className, act, yesFirst) {
    write($('ask-title'), title);
    $('ask-list').replaceChildren(...lines.map((line) => el('li', '', line)));
    write($('ask-yes'), yes);
    $('ask-yes').className = className;
    $('ask-yes').onclick = () => {
        $('ask').close();
        act();
    };
    $('ask').showModal();
    $(yesFirst ? 'ask-yes' : 'ask-no').focus();
}

async function run(job) {
    noteUntil = 0;
    draw();
    const result = await job;
    draw();
    return result;
}

/** Checked again, because the desk may have changed while we asked. */
function sendNow() {
    if (desk.whyNotSend(isLive()) === null) {
        run(sender.send());
    }
}

function send() {
    if ($('ask').open || desk.whyNotSend(isLive()) !== null) {
        return;
    }
    const found = unusual(desk);
    if (found.length === 0) {
        sendNow();
        return;
    }
    ask('This is an unusual change', found.map(({ cells, text }) => (cells.length > 0 ? `${nameCells(desk, cells)}: ${text}` : text)),
        'Send anyway', 'primary', sendNow, false);
}

async function pull(cells) {
    if (desk.toPull(cells, isLive()).length === 0) {
        say(`${nameCells(desk, cells)}: already off`);
        return;
    }
    await run(sender.pull(cells, isLive()));
}

/** One cell at once. More than one always asks, and then does what it asked about and nothing else. */
function resume(cells) {
    const asked = desk.toResume(cells).map((cell) => ({ cell, config: cell.config }));
    if (!isLive() || asked.length === 0) {
        say(isLive() ? 'Nothing to resume here' : 'Not live, so nothing is resumed');
        return;
    }
    const go = async () => {
        const left = asked.length - (isLive() ? await run(sender.resume(asked)) : 0);
        if (left > 0) {
            say(`${left} of ${asked.length} stay off: changed meanwhile, or not live`);
        }
    };
    if (asked.length === 1) {
        go();
        return;
    }
    const off = asked.map(({ cell }) => cell);
    const others = desk.notFromLastPull(off);
    ask(`Resume ${nameCells(desk, off)}?`, others.length === 0 ? ['All of them were switched off by the last pull from this page.']
        : ['These were not switched off by the last pull from this page:', ...listCells(desk, others)],
    'Resume', 'primary', go, false);
}

$('send').append(el('kbd', '', /Mac/.test(navigator.platform) ? '⌘ Enter' : 'Ctrl Enter'));
$('send').addEventListener('click', send);
$('ask-no').addEventListener('click', () => $('ask').close());
$('pull-all').addEventListener('click', () => ask('Pull every pair on every tier?',
    ['Every client is told to stop. What is staged stays staged.'], 'Pull everything', 'pull', () => pull(desk.cells()), true));
$('resume-all').addEventListener('click', () => resume(desk.cells()));

document.addEventListener('keydown', (event) => {
    if (event.key === 'Enter' && (event.ctrlKey || event.metaKey)) {
        event.preventDefault();
        if (!event.repeat) {
            send();
        }
    } else if (event.target === document.body && event.key.startsWith('Arrow') && selected !== null) {
        // The button that had the focus has gone.
        event.preventDefault();
        blotter.focus(selected);
    }
});

window.addEventListener('beforeunload', (event) => {
    const unfinished = desk.cells().some((cell) => cell.staged || cell.typed.size > 0 || cell.inFlight > 0);
    if (unfinished || desk.latePulls().length > 0) {
        event.preventDefault();
    }
});

draw();

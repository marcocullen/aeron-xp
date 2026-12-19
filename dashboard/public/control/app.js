import { $, el } from '../page.js';
import { Stream } from '../stream.js';
import { Blotter, write } from './blotter.js';
import { Desk, SLOW_MILLIS } from './desk.js';
import { Sender } from './sender.js';
import { Ticket } from './ticket.js';
import { Tray, nameCells } from './tray.js';
import { unusual } from './unusual.js';

/** Six missed messages. */
const QUIET_MILLIS = 1500;
const ANSWER_MILLIS = 10_000;
const LATE_PULL_MILLIS = 1000;
const NOTE_MILLIS = 4000;
const MAX_ASKED = 8;

const desk = new Desk();
/** The pair in the ticket, and the tier in it. Tier 0 is the pair as a whole. */
let selected = null;
let note = null;
let noteUntil = 0;
/** A pull that failed, until it works or is dismissed. */
let failedPull = null;

const sender = new Sender(desk, async (body) => {
    const response = await fetch('../changes', {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
        signal: AbortSignal.timeout(ANSWER_MILLIS),
    });
    // A page from a proxy or an empty answer is not JSON. The status still counts.
    return { status: response.status, body: await response.json().catch(() => null) };
}, async () => (await fetch('../snapshot', { signal: AbortSignal.timeout(2000) })).json());

const stream = new Stream('../events', (message) => {
    if (desk.ingest(message)) {
        redraw();
        if (selected === null) {
            selected = { symbol: desk.pairs[0].symbol, tier: desk.tiers[0].id };
            draw();
            // So that the keys work at once.
            blotter.focus(selected);
        }
    }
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
    drawStatus();
    if (selected === null) {
        return;
    }
    blotter.draw(selected, isLive());
    ticket.draw(selected, isLive());
    tray.draw(isLive(), Date.now() < noteUntil ? note : null);
    $('resume-all').disabled = !isLive() || desk.toResume(desk.cells()).length === 0;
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
    const pulling = desk.log.filter((entry) => entry.kind === 'pull' && entry.state === 'sending'
        && Date.now() - entry.at > LATE_PULL_MILLIS);
    if (pulling.length > 0) {
        alarms.push(`NOT PULLED YET: ${pulling.map((entry) => nameCells(desk, entry.cells)).join('; ')}. Still trying.`);
    }
    if (failedPull) {
        alarms.push(`PULL NOT CONFIRMED: ${nameCells(desk, failedPull.entry.cells)}. ${failedPull.entry.text}.`);
    }
    if (selected !== null && !isLive()) {
        alarms.push(`NOT LIVE. Nothing heard from the control service since ${since}. These prices are old. `
            + 'Pull still works if it can be reached.');
    } else if (selected !== null) {
        const cells = desk.cells();
        const stale = cells.filter((cell) => desk.isOld(cell));
        if (stale.length > 0) {
            alarms.push(stale.length === cells.length
                ? 'NO PRICES FROM THE ENGINE. What is shown is old, and changes do not become live.'
                : `Prices are old for ${nameCells(desk, stale)}.`);
        }
        const slow = desk.log.filter((entry) => entry.state === 'pending' && Date.now() - entry.at > SLOW_MILLIS);
        if (slow.length > 0) {
            alarms.push(`Not confirmed by the engine: ${slow.map((entry) => nameCells(desk, [...entry.waiting])).join('; ')}.`);
        }
    }
    const text = alarms.join(' ');
    const alarm = $('alarm');
    if (alarm.title !== text) {
        alarm.title = text;
        alarm.replaceChildren(...text ? [el('span', 'mark critical'), el('span', 'text', text)] : []);
        if (failedPull) {
            const again = el('button', 'pull', 'Pull again');
            again.addEventListener('click', () => pull(failedPull.entry.cells));
            const dismiss = el('button', '', 'Dismiss');
            dismiss.addEventListener('click', () => {
                failedPull = null;
                draw();
            });
            alarm.append(again, dismiss);
        }
    }
    $('notice').classList.toggle('alarmed', text !== '');
}

// --- Sending

/** Asks, and does it on yes. */
function ask(title, lines, yes, className, act, yesFirst) {
    write($('ask-title'), title);
    $('ask-list').replaceChildren(...lines.slice(0, MAX_ASKED).map((line) => el('li', '', line)),
        ...lines.length > MAX_ASKED ? [el('li', '', `and ${lines.length - MAX_ASKED} more`)] : []);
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
    await job;
    draw();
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
    ask('This is an unusual change', found.map(({ cell, text }) => (cell ? `${nameCells(desk, [cell])}: ${text}` : text)),
        'Send anyway', 'primary', sendNow, false);
}

async function pull(cells) {
    if (desk.toPull(cells, isLive()).length === 0) {
        say(`${nameCells(desk, cells)}: already off`);
        return;
    }
    const pulling = sender.pull(cells, isLive());
    const entry = desk.log[0];
    await run(pulling);
    if (entry.state === 'failed') {
        failedPull = { entry };
    } else if (failedPull?.entry.cells.every((cell) => entry.cells.includes(cell))) {
        failedPull = null;
    }
    draw();
}

function resume(cells) {
    if (isLive() && desk.toResume(cells).length > 0) {
        run(sender.resume(cells));
    }
}

$('send').append(el('kbd', '', /Mac/.test(navigator.platform) ? '⌘ Enter' : 'Ctrl Enter'));
$('send').addEventListener('click', send);
$('ask-no').addEventListener('click', () => $('ask').close());
$('pull-all').addEventListener('click', () => ask('Pull every pair on every tier?',
    ['Every client is told to stop. What is staged stays staged.'], 'Pull everything', 'pull', () => pull(desk.cells()), true));
$('resume-all').addEventListener('click', () => {
    const off = desk.toResume(desk.cells());
    ask(`Resume all ${off.length} cells that are off?`, ['Also those that were off before the last pull.'],
        'Resume everything', 'primary', () => resume(desk.cells()), false);
});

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
    if (desk.stagedCells().length > 0) {
        event.preventDefault();
    }
});

draw();

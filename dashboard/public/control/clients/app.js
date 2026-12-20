import { $, el } from '../../page.js';
import { Stream } from '../../stream.js';
import { ask } from '../ask.js';
import { Sender, postTo } from '../sender.js';
import { Tray } from '../tray.js';
import { Book } from './book.js';
import { List } from './list.js';
import { Ticket } from './ticket.js';
import { unusual } from './unusual.js';
import { clientWords, nameOf } from './words.js';

const CLIENTS = '../../clients';
const NOTE_MILLIS = 4000;
const TYPING_MILLIS = 150;
/** As many as the service gives in one answer. */
const MOST_IDS = 50;

const book = new Book();
let note = null;
let noteUntil = 0;

async function load(query) {
    const response = await fetch(`${CLIENTS}?${new URLSearchParams(query)}`, { signal: AbortSignal.timeout(3000) });
    if (!response.ok) {
        throw new Error(`${response.status}`);
    }
    return response.json();
}

const byIds = (clients) => load({ ids: [...new Set(clients.map(({ id }) => id))].slice(0, MOST_IDS).join() });

const sender = new Sender(book, postTo(`${CLIENTS}/changes`), (cells) => byIds(cells.map((cell) => cell.client ?? cell)));

// --- Finding clients

/** Which answer belongs to what is in the search field now. */
let searches = 0;
let unreachable = false;
let seenRevision = null;
let refreshing = false;

async function search() {
    const number = ++searches;
    try {
        const found = await load({ find: $('find').value });
        unreachable = false;
        if (number === searches) {
            book.ingest(found, true);
            if (book.selected === null) {
                await selectFirst();
            }
        }
    } catch {
        unreachable = true;
    }
    draw();
}

/** The client in the address, as in /control/clients/#2, or else the first. */
async function selectFirst() {
    const id = Number(location.hash.slice(1));
    if (Number.isSafeInteger(id) && id > 0 && !book.client(id)) {
        book.ingest(await byIds([{ id }]));
    }
    book.selected = book.client(id) ?? book.shown[0] ?? null;
}

/** Somebody has changed something, so all that we show or wait for is read again. At most once a second, and one at a time. */
async function refresh(revision) {
    if (refreshing || revision === seenRevision) {
        return;
    }
    refreshing = true;
    try {
        await search();
        const others = book.others();
        for (let i = 0; i < others.length; i += MOST_IDS) {
            book.ingest(await byIds(others.slice(i, i + MOST_IDS)));
        }
        if (!unreachable) {
            seenRevision = revision;
        }
    } catch {
        unreachable = true;
    } finally {
        refreshing = false;
        draw();
    }
}

const stream = new Stream(`${CLIENTS}/events`, (event) => {
    const isNew = book.hear(event);
    if (isNew) {
        refresh(event.revision);
        redraw();
    }
    return isNew;
}, redraw);

const isLive = () => stream.state === 'live' && !unreachable;

let typing;
$('find').addEventListener('input', () => {
    clearTimeout(typing);
    typing = setTimeout(search, TYPING_MILLIS);
});
$('find').addEventListener('keydown', (event) => {
    if (event.key === 'ArrowDown' && book.shown.length > 0) {
        event.preventDefault();
        select(book.shown.includes(book.selected) ? book.selected : book.shown[0]);
        list.focus();
    }
});

// --- The parts of the page

const list = new List(book, { select, edit: () => ticket.focus(), pull, resume });
const ticket = new Ticket(book, { leave: () => list.focus(), changed: draw, pull, resume });
const tray = new Tray(book, {
    changed: draw,
    go: (client, at) => {
        select(client);
        ticket.focus(at);
    },
}, clientWords);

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
    if (book.selected === null) {
        return;
    }
    list.draw(isLive());
    ticket.draw(isLive());
    tray.draw(isLive(), Date.now() < noteUntil ? note : null);
    drawInstances();
}

function select(client) {
    if (client !== book.selected) {
        book.selected = client;
        history.replaceState(null, '', `#${client.id}`);
        draw();
    }
}

function say(text) {
    note = text;
    noteUntil = Date.now() + NOTE_MILLIS;
    draw();
}

// --- Who has it, and what is wrong

function drawInstances() {
    const instances = book.live?.instances ?? [];
    const lines = instances.map((instance) => ({ name: `Instance ${instance.instance}`, ...book.stateOfInstance(instance) }));
    if (lines.length === 0) {
        lines.push({ name: 'None heard.', level: 'warning', text: 'What is set here is saved, and nobody uses it yet' });
    }
    const key = JSON.stringify(lines);
    if ($('instances').dataset.key !== key) {
        $('instances').dataset.key = key;
        $('instances').replaceChildren(...lines.map(({ name, level, text }) =>
            el('li', '', el('span', `mark ${level}`), el('b', '', name), ` ${text}`)));
    }
}

function drawStatus() {
    const [level, text] = stream.state === 'connecting' || book.selected === null ? ['warning', 'Waiting for the control service']
        : isLive() ? ['good', 'Live'] : ['critical', 'Not live'];
    if ($('status').textContent !== text) {
        $('status').replaceChildren(el('span', `mark ${level}`), text);
    }
    document.body.classList.toggle('waiting', book.selected === null);
    document.body.classList.toggle('stale', book.selected !== null && !isLive());
    drawAlarm();
}

function drawAlarm() {
    const alarms = [];
    const pulls = book.latePulls();
    if (pulls.length > 0) {
        const trying = pulls.some((target) => target.inFlight > 0) ? ' Still trying.' : '';
        alarms.push(`NOT CONFIRMED OFF: ${nameOf(pulls)}. They may still get a price.${trying}`);
    }
    if (book.selected !== null && !isLive()) {
        alarms.push('NOT LIVE. Nothing heard from the control service. What is shown may be old. Pull still works if it can be reached.');
    } else {
        const silent = (book.live?.instances ?? []).filter((each) => book.isSilent(each));
        if (silent.length > 0) {
            alarms.push(`RFQ instance ${silent.map(({ instance }) => instance).join(' and ')} not heard. `
                + 'If it still runs, it answers with what it had.');
        }
    }
    const text = alarms.join(' ');
    const alarm = $('alarm');
    if (alarm.dataset.text !== text) {
        alarm.dataset.text = text;
        alarm.replaceChildren(...text ? [el('span', 'mark critical'), el('span', 'text', text)] : []);
        if (pulls.length > 0) {
            const again = el('button', 'pull', 'Pull again');
            again.addEventListener('click', () => book.latePulls().forEach(pull));
            alarm.append(again);
        }
    }
    alarm.title = text;
    $('notice').classList.toggle('alarmed', text !== '');
}

// --- Sending

async function run(job) {
    noteUntil = 0;
    draw();
    const result = await job;
    draw();
    return result;
}

/** Checked again, because something may have changed while we asked. */
function sendNow() {
    if (book.whyNotSend(isLive()) === null) {
        run(sender.send());
    }
}

function send() {
    if ($('ask').open || book.whyNotSend(isLive()) !== null) {
        return;
    }
    const found = unusual(book);
    if (found.length === 0) {
        sendNow();
        return;
    }
    ask('This is an unusual change', found.map(({ cells, text }) => (cells.length > 0 ? `${nameOf(cells)}: ${text}` : text)),
        'Send anyway', 'primary', sendNow);
}

async function pull(target) {
    if (book.toPull([target], isLive()).length === 0) {
        say(`${nameOf([target])}: already off`);
        return;
    }
    await run(sender.pull([target], isLive()));
}

/** At once, unless it would also switch on a pair that was switched off by itself. */
function resume(target) {
    const asked = [{ cell: target, config: target.config }];
    if (!isLive() || book.toResume([target]).length === 0) {
        say(isLive() ? 'Nothing to resume here' : 'Not live, so nothing is resumed');
        return;
    }
    const go = async () => {
        if (!isLive() || await run(sender.resume(asked)) === 0) {
            say(`${nameOf([target])} stays as it is: changed meanwhile, or not live`);
        }
    };
    const others = target === target.client.target() ? book.offForAnotherReason(target.client) : [];
    if (others.length === 0) {
        go();
    } else {
        ask(`Resume ${nameOf([target])} for every pair?`,
            [`Switched off separately, and perhaps for a reason: ${others.join(', ')}`], 'Resume', 'primary', go);
    }
}

$('send').append(el('kbd', '', /Mac/.test(navigator.platform) ? '⌘ Enter' : 'Ctrl Enter'));
$('send').addEventListener('click', send);

document.addEventListener('keydown', (event) => {
    if (event.key === 'Enter' && (event.ctrlKey || event.metaKey)) {
        event.preventDefault();
        if (!event.repeat) {
            send();
        }
    } else if (event.key === '/' && event.target.tagName !== 'INPUT' && !$('ask').open) {
        event.preventDefault();
        $('find').select();
    }
});

// Another client in the address of the same page.
window.addEventListener('hashchange', async () => {
    try {
        await selectFirst();
    } catch {
        unreachable = true;
    }
    draw();
});

window.addEventListener('beforeunload', (event) => {
    const unfinished = book.cells().some((client) => client.staged || client.typed.size > 0 || client.inFlight > 0);
    if (unfinished || book.latePulls().length > 0) {
        event.preventDefault();
    }
});

draw();
search();

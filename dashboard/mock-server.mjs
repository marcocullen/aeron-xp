// A stand-in for the observation service, for working on the dashboard. The numbers are made up. No dependencies.
//
//   node dashboard/mock-server.mjs [--port=8090] [--fault=lost,silent] [--uptime=600]
//
// Faults can also be switched while it runs: open http://localhost:8090/mock

import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { faultsPage, servePublic } from './mock-pages.mjs';

const FAULTS = {
    stall: 'The engine pauses for a moment every 20 s: latencies and conflation jump',
    lost: 'The feed handler loses timing records',
    silent: 'The engine goes silent',
    'no-engine': 'The engine is not there yet',
    'no-rfq': 'No RFQ instance was ever started',
    'one-rfq': 'Only one RFQ instance was ever started',
    'rfq-killed': 'RFQ instance 1 is killed. Switched off again, it starts anew',
    'rfq-starting': 'RFQ instance 2 has not heard of every client',
    'rfq-busy': 'RFQ instance 2 cannot keep up',
    'no-ticks': 'The vendor stops sending',
    quiet: 'The stream stays open and says nothing',
    down: 'The stream is cut and refused',
};
const RESTARTS = { 'restart-engine': 'Restart the engine', 'restart-service': 'Restart the observation service' };

const args = Object.fromEntries(process.argv.slice(2).map((arg) => arg.replace(/^--/, '').split('=')));
const port = Number(args.port ?? 8090);
const uptimeSeconds = Number(args.uptime ?? 600);
const faults = new Set((args.fault ?? '').split(',').filter(Boolean));
for (const fault of faults) {
    if (!(fault in FAULTS)) {
        console.error(`No fault "${fault}". There are: ${Object.keys(FAULTS).join(', ')}`);
        process.exit(1);
    }
}

const TICKS = 200_000;
/** Of a busy stage only one in so many is drawn, and counted that many times. */
const TICKS_A_SAMPLE = 10;
/** Quotes and breakouts a second for 28 pairs. */
const TIERS = { House: [112, 0], Platinum: [5600, 900], Gold: [2800, 350], Silver: [1120, 100], Bronze: [280, 20] };
const CLOCK_STEP = 125 / 3;
const bounds = JSON.parse(await readFile(new URL('./sample-snapshot.json', import.meta.url))).bucketUpperNanos;

// Median and spread (sigma of the log) of each stage, and whether it crosses a network.
const FEED_STAGES = [
    ['feed.vendor-hop', 'Vendor to feed handler', 29_000, 0.45, true],
    ['feed.map', 'Decode and map', 70, 0.5],
    ['feed.cleanse', 'Cleanse', 35, 0.4],
    ['feed.publish', 'Publish quote', 90, 0.5],
    ['feed.total', 'Feed handler total', 250, 0.6],
];
const ENGINE_STAGES = [
    ['engine.hop', 'Feed handler to engine', 20_000, 0.5, true],
    ['engine.store', 'Decode and store', 110, 0.5],
    ['engine.dirty-wait', 'Wait for its turn', 400, 0.9],
    ['engine.aggregate', 'Aggregate', 90, 0.4],
    ['engine.throttle-hold', 'Held by the throttle', 4_000_000, 0.9],
    ['engine.price', 'Price', 39, 0.4],
    ['engine.publish', 'Publish client quote', 120, 0.5],
    ['total.tick-to-quote', 'Tick to quote', 21_600, 0.5, true],
    ['total.oldest-quote', 'Oldest quote in the price', 22_900, 0.6, true],
];

const RFQ_STAGES = [
    ['rfq.hop', 'Engine to RFQ service', 26_000, 0.5, true],
    ['rfq.shelf', 'Price waits to be asked for', 9_000_000, 1],
    ['rfq.answer', 'Answer a request', 900, 0.4],
];
const REQUESTS = 10_000;

/** A histogram with buckets 1% wide. */
class Samples {
    count = 0;
    total = 0;
    max = 0;
    cells = new Map();

    add(value, times = 1) {
        this.count += times;
        this.total += value * times;
        this.max = Math.max(this.max, value);
        const cell = value < 1 ? -1 : Math.floor(Math.log(value) / 0.01);
        this.cells.set(cell, (this.cells.get(cell) ?? 0) + times);
    }

    merge(other, times = 1) {
        this.count += other.count * times;
        this.total += other.total * times;
        this.max = Math.max(this.max, other.max);
        for (const [cell, count] of other.cells) {
            this.cells.set(cell, (this.cells.get(cell) ?? 0) + count * times);
        }
    }

    summary(withTail) {
        const points = [['p50', 0.5], ['p90', 0.9], ['p99', 0.99], ['p999', 0.999], ...withTail ? [['p9999', 0.9999], ['p99999', 0.99999]] : []];
        const result = { count: this.count, mean: this.count ? Number((this.total / this.count).toFixed(1)) : 0 };
        const cells = [...this.cells].sort((a, b) => a[0] - b[0]);
        for (const [name, fraction] of points) {
            let left = Math.ceil(this.count * fraction);
            const found = cells.find(([, count]) => (left -= count) <= 0);
            result[name] = !found || found[0] < 0 ? 0 : Math.min(this.max, Math.round(Math.exp((found[0] + 1) * 0.01)));
        }
        return { ...result, max: this.max };
    }
}

const normal = () => Math.sqrt(-2 * Math.log(1 - Math.random())) * Math.cos(2 * Math.PI * Math.random());

class Stage {
    recent = [];
    sinceStart = new Samples();

    constructor(processName, [key, label, median, sigma, network]) {
        Object.assign(this, { processName, key, label, median, sigma, network });
    }

    second(count, { slower = 1, stalled = 0, earlier = 0 }) {
        const times = count > 20_000 ? TICKS_A_SAMPLE : 1;
        const samples = Math.round(count / times);
        const second = new Samples();
        this.buckets = new Array(bounds.length).fill(0);
        for (let i = 0; i < samples; i++) {
            let nanos = this.median * slower * Math.exp(this.sigma * normal());
            if (Math.random() < 0.0004) {
                nanos += 3000 * Math.exp(1.2 * normal());
            }
            if (Math.random() < stalled) {
                nanos += Math.random() * 12e6;
            }
            // Times come from two readings of a clock that moves in steps.
            nanos = Math.round(Math.floor(nanos / CLOCK_STEP + Math.random()) * CLOCK_STEP);
            second.add(nanos, times);
            const bucket = bounds.findIndex((bound) => nanos <= bound);
            this.buckets[bucket < 0 ? bounds.length - 1 : bucket] += times;
        }
        this.recent = [...this.recent, second].slice(-10);
        this.sinceStart.merge(second, 1 + earlier);
        return second;
    }

    json() {
        const ten = new Samples();
        this.recent.forEach((second) => ten.merge(second));
        return {
            process: this.processName, key: this.key, label: this.label,
            lastSecond: this.recent.at(-1).summary(false), lastTenSeconds: ten.summary(false),
            sinceStart: this.sinceStart.summary(true), buckets: this.buckets,
        };
    }
}

class Process {
    lostRecords = 0;
    heard = Date.now();
    counters = {};

    constructor(name, kind, stages) {
        Object.assign(this, { name, kind });
        this.stages = stages.map((stage) => new Stage(name, stage));
    }

    count(changes, times) {
        for (const [label, change] of Object.entries(changes)) {
            this.counters[label] = (this.counters[label] ?? 0) + Math.round(change) * times;
        }
        this.heard = Date.now() - Math.round(Math.random() * 200);
    }

    json(now) {
        return {
            name: this.name, kind: this.kind, silentMillis: now - this.heard, lostRecords: this.lostRecords, counters: { ...this.counters },
        };
    }
}

const newFeed = () => new Process('feed-handler-1', 'feed-handler', FEED_STAGES);
const newEngine = () => new Process('engine-1', 'engine', ENGINE_STAGES);
const newRfq = (id) => new Process(`rfq-${id}`, 'rfq', RFQ_STAGES);
/** By number, those that were ever started. */
const rfqs = new Map();
let rfqEarlier = uptimeSeconds;
let feed = newFeed();
let engine = newEngine();
let feedEarlier = uptimeSeconds;
let engineEarlier = uptimeSeconds;
let seconds = 0;

function nextMessage() {
    seconds++;
    const ticks = faults.has('no-ticks') ? 0 : Math.round(TICKS * (1 + 0.25 * Math.sin(seconds / 25) + 0.04 * normal()));
    const slower = 1 + 0.12 * Math.sin(seconds / 40);
    const stalled = faults.has('stall') && seconds % 20 === 0;

    const rejected = ticks > 0 && Math.random() < 0.2 ? 1 : 0;
    feed.count({
        received: ticks, published: ticks - rejected, withdrawalsPublished: rejected, malformed: 0, badPrice: 0, crossed: rejected,
        ticksMissed: 0, sequenceResets: 0, notConnected: 0, backPressured: stalled ? 180 : 0,
    }, 1 + feedEarlier);
    feed.stages.forEach((stage) => stage.second(ticks, { slower: stage.network ? slower : 1, earlier: feedEarlier }));
    feedEarlier = 0;
    if (faults.has('lost') && Math.random() < 0.5) {
        feed.lostRecords += Math.round(Math.random() * 900);
    }

    if (!faults.has('silent') && !faults.has('no-engine')) {
        const conflated = Math.round(ticks * (stalled ? 0.7 : 0.24 + 0.02 * normal()));
        const books = ticks - conflated;
        const tiers = {};
        let quotes = 0;
        let atOnce = 0;
        for (const [tier, [onTheBeat, early]] of Object.entries(TIERS)) {
            const breakouts = ticks === 0 ? 0 : Math.round(early * (1 + 0.3 * normal()));
            const sent = Math.min(books, onTheBeat) + breakouts;
            Object.assign(tiers, { ['sent' + tier]: sent, ['held' + tier]: books - sent, ['breakouts' + tier]: breakouts });
            quotes += sent;
            atOnce += breakouts;
        }
        engine.count({
            received: ticks, malformed: 0, accepted: ticks, conflated, booksTaken: quotes, booksRefused: stalled ? 12 : 0,
            clientNotConnected: 0, clientBackPressured: stalled ? 12 : 0, ...tiers,
            configReceived: 140, configNotNewer: 140,
        }, 1 + engineEarlier);
        const samples = {
            'engine.hop': ticks, 'engine.store': ticks, 'engine.dirty-wait': books, 'engine.aggregate': books,
            'engine.throttle-hold': quotes - atOnce, 'total.tick-to-quote': atOnce,
        };
        engine.stages.forEach((stage) => stage.second(samples[stage.key] ?? quotes, {
            slower: stage.network ? slower : 1, earlier: engineEarlier,
            stalled: stalled && (stage.network || stage.key === 'engine.dirty-wait') ? 0.3 : 0,
        }));
        engineEarlier = 0;
    }

    nextRfq();

    const now = Date.now();
    const present = [feed, ...faults.has('no-engine') ? [] : [engine], ...rfqs.values()];
    return {
        time: now, bucketUpperNanos: bounds, processes: present.map((each) => each.json(now)),
        stages: present.flatMap((each) => each.stages.filter((stage) => stage.buckets).map((stage) => stage.json())),
    };
}

/** Clients keep to one instance while it answers, and those of one that is killed go to the other. */
function nextRfq() {
    const wanted = faults.has('no-rfq') ? [] : faults.has('one-rfq') ? [1] : [1, 2];
    const answering = wanted.filter((id) => !(id === 1 && faults.has('rfq-killed')) && !(id === 2 && faults.has('rfq-starting')));
    for (const id of wanted) {
        if (id === 1 && faults.has('rfq-killed')) {
            continue;
        }
        const before = rfqs.get(id);
        const restarted = before && Date.now() - before.heard > 2500;
        const instance = before && !restarted ? before : newRfq(id);
        rfqs.set(id, instance);
        const earlier = before ? 0 : rfqEarlier;
        const ready = answering.includes(id);
        const isBusy = id === 2 && faults.has('rfq-busy');
        const all = Math.round(REQUESTS / answering.length * (1 + 0.05 * normal()));
        const requests = ready ? all : 40;
        const busy = isBusy ? Math.round(requests * 0.2) : 0;
        const noMatch = Math.round(requests * 0.06);
        const dropped = isBusy ? 3 : 0;
        const answers = ready ? { answeredQuoted: requests - busy - noMatch - dropped, answeredNoMatch: noMatch, answeredNotReady: 0, answeredBusy: busy }
            : { answeredQuoted: 0, answeredNoMatch: 0, answeredNotReady: requests, answeredBusy: 0 };
        instance.count({
            quotesReceived: 9800, quotesMalformed: 0, quotesRefused: 0, quotesKept: 9800, quotesMissed: isBusy ? 12 : 0,
            requestsReceived: requests, requestsUnreadable: 0, ...answers, answeredNoPrice: 0, answeredBadRequest: 0, answeredUnknownClient: 0,
            answersDropped: dropped, busyOverRate: 0, busyWaiting: busy, sessionsRefused: 0, enginesLost: 0,
            clientsReceived: 1000, clientsRefused: 0, clientsRingFull: 0,
        }, 1 + earlier);
        instance.count({ serviceWorkingNanos: isBusy ? 930e6 : 20e6 + requests * 4000, driverWorkingNanos: 60e6 + requests * 8000 }, 1 + earlier);
        Object.assign(instance.counters, { ready: ready ? 1 : 0, sessionsOpened: 32, sessionsClosed: 0 });
        const samples = { 'rfq.hop': 9800, 'rfq.shelf': answers.answeredQuoted, 'rfq.answer': requests };
        instance.stages.forEach((stage) => stage.second(samples[stage.key], { earlier, slower: isBusy && stage.key === 'rfq.answer' ? 40 : 1 }));
    }
    for (const id of rfqs.keys()) {
        if (!wanted.includes(id)) {
            rfqs.delete(id);
        }
    }
    rfqEarlier = 0;
}

function restart(what) {
    if (what === 'restart-engine') {
        engine = newEngine();
        engineEarlier = 0;
    } else {
        // The processes carry on counting. Only what the service merged itself is lost.
        for (const stage of [feed, engine, ...rfqs.values()].flatMap((each) => each.stages)) {
            stage.recent = [];
            stage.sinceStart = new Samples();
            stage.buckets = null;
        }
    }
}

const clients = new Set();
let latest = JSON.stringify(nextMessage());
setInterval(() => {
    latest = JSON.stringify(nextMessage());
    if (faults.has('down')) {
        clients.forEach((client) => client.destroy());
    } else if (!faults.has('quiet')) {
        clients.forEach((client) => client.write(`data: ${latest}\n\n`));
    }
}, 1000);

createServer(async (request, response) => {
    const { pathname } = new URL(request.url, 'http://localhost');
    const send = (status, type, body) => {
        response.writeHead(status, { 'Content-Type': `${type}; charset=utf-8`, 'Access-Control-Allow-Origin': '*', 'Cache-Control': 'no-store' });
        response.end(body);
    };
    if (pathname === '/events') {
        if (faults.has('down')) {
            send(503, 'text/plain', 'down');
            return;
        }
        response.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache', 'Access-Control-Allow-Origin': '*' });
        response.flushHeaders();
        clients.add(response);
        response.on('close', () => clients.delete(response));
    } else if (pathname === '/snapshot') {
        send(200, 'application/json', latest);
    } else if (pathname.startsWith('/mock')) {
        const what = pathname.split('/')[2];
        if (what in RESTARTS) {
            restart(what);
        } else if (what in FAULTS && !faults.delete(what)) {
            faults.add(what);
        }
        if (what) {
            response.writeHead(303, { Location: '/mock' });
            response.end();
            return;
        }
        send(200, 'text/html', faultsPage({ ...FAULTS, ...RESTARTS }, faults));
    } else {
        await servePublic(response, pathname);
    }
}).listen(port, 'localhost', () => console.log(`Dashboard on http://localhost:${port}, faults on http://localhost:${port}/mock`));

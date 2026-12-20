// A stand-in for the control service and what is behind it, for working on the control panel and the clients' page. The market
// is made up. No dependencies.
//
//   node dashboard/mock-control.mjs [--port=8091] [--fault=slow,refuse]
//
// Faults can also be switched while it runs: open http://localhost:8091/mock

import { createServer } from 'node:http';
import { pathToFileURL } from 'node:url';
import { MockClients } from './mock-clients.mjs';
import { faultsPage, servePublic } from './mock-pages.mjs';
import { FIELDS, check, showWithUnit, valueOf } from './public/control/fields.js';
import { priceOf } from './public/control/price.js';

const FAULTS = {
    conflict: 'Someone else changes a cell just before your next change arrives. Switches itself off',
    silent: 'The engine goes silent: ages grow and nothing becomes live',
    slow: 'A change is answered after 4 s',
    refuse: 'Every change is refused with a 400',
    lost: 'The next change is never answered, and nothing is changed. Switches itself off',
    unheard: 'The service has restarted, and has not heard the engine yet',
    hang: 'A change gets no answer: the connection is cut, and nothing is changed',
    quiet: 'The stream stays open and says nothing',
    down: 'The stream is cut and refused',
    behind: 'RFQ instance 2 hears no changes to clients, and gets the list from the start once this is off',
    gone: 'RFQ instance 2 says nothing',
    none: 'No RFQ instance has been heard since the service started',
};
const ACTIONS = {
    someone: 'Someone else changes the skew of EURUSD for Gold, and that of client 2, now',
};

const MESSAGE_MILLIS = 250;
const SLOW_MILLIS = 4000;
const MAX_BODY_BYTES = 1_000_000;
const BAND_VOLUMES = [1_000_000, 5_000_000, 10_000_000, 25_000_000];
const LIMITS = {
    markupTicks: [0, 200], minSpreadTicks: [0, 5000], maxSpreadTicks: [1, 5000], skewTicks: [-100, 100],
    intervalMicros: [0, 60_000_000], breakoutMilliBps: [0, 100_000], breakoutFloorMicros: [0, 60_000_000],
    maxVolume: [1_000_000, 1_000_000_000],
};
// Id, label, markup, minimum spread, interval, breakout, floor.
const TIERS = [
    [1, 'Platinum', [0, 1, 2, 4], 2, 5000, 50, 1000],
    [2, 'Gold', [2, 3, 5, 8], 5, 10_000, 100, 2000],
    [3, 'Silver', [6, 8, 11, 16], 10, 25_000, 200, 5000],
    [4, 'Bronze', [15, 19, 25, 35], 25, 100_000, 500, 20_000],
];
const PAIRS = {
    EURUSD: 1.085, GBPUSD: 1.27, USDJPY: 150, AUDUSD: 0.655, USDCHF: 0.885, USDCAD: 1.362, NZDUSD: 0.608,
    EURGBP: 0.8543, EURJPY: 162.75, EURCHF: 0.9602, EURAUD: 1.6565, EURCAD: 1.4778, EURNZD: 1.7845,
    GBPJPY: 190.5, GBPCHF: 1.124, GBPAUD: 1.9389, GBPCAD: 1.7297, GBPNZD: 2.0888,
    AUDJPY: 98.25, AUDCHF: 0.5797, AUDCAD: 0.8921, AUDNZD: 1.0773,
    NZDJPY: 91.2, NZDCHF: 0.5381, NZDCAD: 0.8281, CADJPY: 110.13, CADCHF: 0.6498, CHFJPY: 169.49,
};

/** The way to the engine and back takes a moment. */
const whenLive = () => Date.now() + 60 + Math.random() * 250;

const normal = () => Math.sqrt(-2 * Math.log(1 - Math.random())) * Math.cos(2 * Math.PI * Math.random());

function startingPairs(now) {
    return Object.entries(PAIRS).map(([symbol, price], i) => {
        const tickUnits = symbol.endsWith('JPY') ? 100_000 : 1000;
        const twice = symbol.includes('USD') ? 1 : 2;
        return {
            id: i + 1, symbol, tickUnits, mid: price * 1e8 / tickUnits, halfSpread: 1 + i % 3 + 3 * (twice - 1), heard: now,
            tiers: TIERS.map(([tier, , markupTicks, minSpreadTicks, intervalMicros, breakoutMilliBps, breakoutFloorMicros]) => {
                const config = {
                    revision: now, enabled: true, markupTicks: markupTicks.map((ticks) => ticks * twice),
                    minSpreadTicks: minSpreadTicks * twice, maxSpreadTicks: 500, skewTicks: 0, intervalMicros, breakoutMilliBps,
                    breakoutFloorMicros, maxVolume: 25_000_000,
                };
                return { tier, config, live: config, liveFrom: 0, heard: now };
            }),
        };
    });
}

export class MockControl {
    faults;
    clients = new Set();
    #now = Date.now();
    #revision = Date.now();
    #pairs = startingPairs(Date.now());
    #overlays;

    constructor(faults = []) {
        this.faults = new Set(faults);
        this.#overlays = new MockClients(this.faults, this.#pairs.map(({ symbol, tickUnits }) => ({ symbol, tickUnits })));
        // Something to look at.
        this.#set('USDJPY', 4, { enabled: false });
        this.#set('GBPUSD', 2, { skewTicks: 3 });
        this.#set('EURJPY', 3, { skewTicks: -4 });
        this.#set('AUDNZD', 4, { maxSpreadTicks: 60 });
        this.#pairs.at(-1).mid = null;
        this.tick();
        this.server = createServer((request, response) => this.#handle(request, response));
        this.timer = setInterval(() => this.#broadcast(), MESSAGE_MILLIS);
        this.slowTimer = setInterval(() => this.#overlays.broadcast(), 1000);
    }

    listen(port) {
        return new Promise((resolve) => { this.server.listen(port, 'localhost', () => resolve(this.server.address().port)); });
    }

    close() {
        clearInterval(this.timer);
        clearInterval(this.slowTimer);
        this.server.close();
        this.server.closeAllConnections();
    }

    #cell(symbol, tier) {
        return this.#pairs.find((pair) => pair.symbol === symbol)?.tiers.find((cell) => cell.tier === tier);
    }

    #set(symbol, tier, values) {
        const cell = this.#cell(symbol, tier);
        this.#revision = Math.max(this.#revision + 1, Date.now());
        cell.config = { ...cell.config, ...values, revision: this.#revision };
        cell.liveFrom = whenLive();
    }

    /** A moment in the life of the market and the engine. */
    tick() {
        this.#now = Math.max(this.#now + 1, Date.now());
        if (this.faults.has('silent')) {
            return;
        }
        for (const pair of this.#pairs) {
            pair.heard = this.#now - Math.round(Math.random() * 200);
            if (pair.mid !== null && Math.random() < 0.35) {
                pair.mid += 1.6 * normal();
            }
            for (const cell of pair.tiers) {
                cell.heard = this.#now - Math.round(Math.min(900, cell.live.intervalMicros / 1000 * Math.random()));
                if (cell.live.revision !== cell.config.revision && this.#now >= cell.liveFrom) {
                    cell.live = cell.config;
                }
            }
        }
    }

    message() {
        return {
            time: this.#now, bandVolumes: BAND_VOLUMES, tiers: TIERS.map(([id, label]) => ({ id, label })), limits: LIMITS,
            pairs: this.#pairs.map((pair) => {
                const market = this.#market(pair);
                return {
                    id: pair.id, symbol: pair.symbol, tickUnits: pair.tickUnits,
                    market: this.faults.has('unheard') ? null : market && { quote: market, ageMillis: this.#now - pair.heard },
                    tiers: pair.tiers.map((cell) => {
                        if (this.faults.has('unheard')) {
                            return {
                                tier: cell.tier, config: cell.config, liveRevision: null, quote: null, ageMillis: null,
                                quotesPerSecond: 0, breakoutsPerSecond: 0,
                            };
                        }
                        const quote = priceOf(market, cell.live, BAND_VOLUMES, pair.tickUnits);
                        const priced = quote.some(Boolean);
                        const silent = this.faults.has('silent');
                        // About 250 changes a second to send, or one for each time the throttle opens.
                        const most = cell.live.intervalMicros === 0 ? 250 : Math.min(250, 1e6 / cell.live.intervalMicros);
                        const breakouts = cell.live.breakoutMilliBps === 0 ? 0 : 60 / cell.live.breakoutMilliBps;
                        return {
                            tier: cell.tier, config: cell.config, liveRevision: cell.live.revision, quote: priced ? quote : null,
                            ageMillis: this.#now - cell.heard,
                            quotesPerSecond: silent ? 0 : priced ? Math.round(most * (0.94 + 0.06 * Math.random())) : 1,
                            breakoutsPerSecond: silent || !priced ? 0 : Math.round(breakouts * (8 + 4 * Math.random())) / 10,
                        };
                    }),
                };
            }),
        };
    }

    /** Wider for larger sizes, and rounded out to a tick as the house view is. */
    #market({ mid, halfSpread, tickUnits }) {
        return mid === null ? null : BAND_VOLUMES.map((_, band) => {
            const half = halfSpread * [0.6, 1.3, 2.4, 4.5][band];
            return [Math.floor(mid - half) * tickUnits, Math.ceil(mid + half) * tickUnits];
        });
    }

    #broadcast() {
        this.tick();
        if (this.faults.has('down')) {
            this.clients.forEach((client) => client.destroy());
        } else if (!this.faults.has('quiet')) {
            const text = `data: ${JSON.stringify(this.message())}\n\n`;
            this.clients.forEach((client) => client.write(text));
        }
    }

    async #handle(request, response) {
        const { pathname, searchParams } = new URL(request.url, 'http://localhost');
        const json = (status, body) => {
            response.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-cache' });
            response.end(JSON.stringify(body));
        };
        if (!ours(request)) {
            json(403, { problems: [problem('Only this service\'s own pages may ask')] });
        } else if (pathname === '/') {
            response.writeHead(302, { Location: '/control/' }).end();
        } else if (pathname === '/events' || pathname === '/snapshot') {
            if (this.faults.has('down')) {
                json(503, {});
            } else if (pathname === '/snapshot') {
                json(200, this.message());
            } else {
                response.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' });
                response.flushHeaders();
                this.clients.add(response);
                response.on('close', () => this.clients.delete(response));
            }
        } else if (pathname === '/changes') {
            await this.#changes(request, response, json, (text) => this.#answer(text));
        } else if (pathname === '/clients/changes') {
            await this.#changes(request, response, json, (text) => this.#overlays.change(text));
        } else if (pathname === '/clients/events' && !this.faults.has('down')) {
            this.#overlays.join(response);
        } else if (pathname.startsWith('/clients')) {
            json(...this.faults.has('down') ? [503, {}] : this.#overlays.find(searchParams));
        } else if (pathname.startsWith('/mock')) {
            this.#switch(pathname.split('/')[2], response);
        } else {
            await servePublic(response, pathname);
        }
    }

    #switch(what, response) {
        if (what === 'someone') {
            this.#someoneElse('EURUSD', 2);
            this.#overlays.someoneElse(2);
        } else if (what in FAULTS && !this.faults.delete(what)) {
            this.faults.add(what);
        }
        if (what) {
            response.writeHead(303, { Location: '/mock' }).end();
        } else {
            response.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
            response.end(faultsPage({ ...FAULTS, ...ACTIONS }, this.faults));
        }
    }

    #someoneElse(symbol, tier) {
        const { skewTicks } = this.#cell(symbol, tier).config;
        this.#set(symbol, tier, { skewTicks: skewTicks > 90 ? 0 : skewTicks + 2 });
    }

    /** @param answer gives the status and body for the text of a good request. */
    async #changes(request, response, json, answer) {
        if (request.method !== 'POST') {
            json(405, { problems: [problem('Only POST')] });
            return;
        }
        if (!/^application\/json\b/.test(request.headers['content-type'] ?? '')) {
            json(415, { problems: [problem('Send application/json')] });
            return;
        }
        let text = '';
        for await (const chunk of request) {
            if (text.length <= MAX_BODY_BYTES) {
                text += chunk;
            }
        }
        if (text.length > MAX_BODY_BYTES) {
            json(413, { problems: [problem('Too large')] });
            return;
        }
        if (this.faults.has('slow')) {
            await new Promise((resolve) => { setTimeout(resolve, SLOW_MILLIS); });
        }
        if (this.faults.has('hang')) {
            response.destroy();
            return;
        }
        if (this.faults.delete('lost')) {
            return;
        }
        const [status, body] = answer(text);
        json(status, body);
    }

    #answer(text) {
        let changes;
        try {
            ({ changes } = JSON.parse(text));
        } catch {
            return [400, { problems: [problem('Not JSON')] }];
        }
        if (!Array.isArray(changes) || changes.length === 0) {
            return [400, { problems: [problem('No changes')] }];
        }
        const problems = this.faults.has('refuse')
            ? [problem('Refused by the mock', changes[0].pair, changes[0].tier, 'skewTicks')]
            : changes.flatMap((each) => this.#problems(each));
        if (problems.length > 0) {
            return [400, { problems }];
        }
        if (this.faults.delete('conflict')) {
            this.#someoneElse(changes[0].pair, changes[0].tier);
        }
        const conflicts = changes
            .filter(({ pair, tier, basedOnRevision }) => this.#cell(pair, tier).config.revision > basedOnRevision)
            .map(({ pair, tier }) => ({ pair, tier, revision: this.#cell(pair, tier).config.revision }));
        if (conflicts.length > 0) {
            return [409, { conflicts }];
        }
        this.#revision = Math.max(this.#revision + 1, Date.now());
        for (const { pair, tier, config } of changes) {
            const cell = this.#cell(pair, tier);
            cell.config = { revision: this.#revision, ...config };
            cell.liveFrom = whenLive();
        }
        return [200, { revision: this.#revision }];
    }

    #problems({ pair, tier, basedOnRevision, config }) {
        if (!this.#cell(pair, tier)) {
            return [problem('No such pair and tier', pair ?? null, tier ?? null)];
        }
        if (!Number.isSafeInteger(basedOnRevision)) {
            return [problem('Missing', pair, tier, 'basedOnRevision')];
        }
        const known = new Set(['enabled', ...FIELDS.map(({ key }) => key)]);
        const wrong = [...known].filter((key) => config?.[key] === undefined).map((key) => problem('Missing', pair, tier, key))
            .concat(Object.keys(config ?? {}).filter((key) => !known.has(key)).map((key) => problem('Unknown', pair, tier, key)));
        return wrong.length > 0 ? wrong : check(config, LIMITS).map(({ field, text }) =>
            problem(`${text}, not ${showWithUnit(field, valueOf(config, field))}`, pair, tier, field.key));
    }
}

const problem = (text, pair = null, tier = null, field = null) => ({ pair, tier, field, text });

function ours({ headers }) {
    const host = headers.host ?? '';
    return ['localhost', '127.0.0.1', '[::1]'].includes(host.replace(/:\d+$/, ''))
        && (!headers.origin || headers.origin === `http://${host}`);
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
    const args = Object.fromEntries(process.argv.slice(2).map((arg) => arg.replace(/^--/, '').split('=')));
    const faults = (args.fault ?? '').split(',').filter(Boolean);
    const unknown = faults.find((fault) => !(fault in FAULTS));
    if (unknown) {
        console.error(`No fault "${unknown}". There are: ${Object.keys(FAULTS).join(', ')}`);
        process.exit(1);
    }
    const port = await new MockControl(faults).listen(Number(args.port ?? 8091));
    console.log(`Control panel on http://localhost:${port}, faults on http://localhost:${port}/mock`);
}

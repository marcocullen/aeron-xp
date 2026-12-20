// A stand-in for the RFQ gateway and the instances behind it, for working on the page that asks for quotes. The market is made
// up. No dependencies.
//
//   node dashboard/mock-rfq.mjs [--port=8093] [--fault=slow,clocks]
//
// Faults can also be switched while it runs: open http://localhost:8093/mock

import { createServer } from 'node:http';
import { pathToFileURL } from 'node:url';
import { faultsPage, ours, servePublic } from './mock-pages.mjs';

/** A fault named as a status makes every answer that status. The first that is on wins. */
const STATUS_FAULTS = {
    'no-match': { status: 'NO_MATCH', reason: 'SPREAD', text: 'Every price is too wide' },
    'no-price': { status: 'NO_PRICE', text: 'Nothing has a price' },
    'bad-request': { status: 'BAD_REQUEST', reason: 'AMOUNT', text: 'The service does not accept the request' },
    'unknown-client': { status: 'UNKNOWN_CLIENT', text: 'The service does not know the client' },
    'not-ready': { status: 'NOT_READY', attempts: 2, text: 'No instance has heard the whole list of clients' },
    busy: { status: 'BUSY', text: 'The client asks more than it may' },
};
const FAULTS = {
    ...Object.fromEntries(Object.entries(STATUS_FAULTS).map(([name, { text }]) => [name, text])),
    slow: 'Every answer takes 1.5 s in the gateway',
    uneven: 'Every other answer takes 0.4 s longer than the next one, so they overtake each other',
    second: 'The instance asked first says nothing, and the other one answers',
    'no-answer': 'No instance answers',
    'no-instance': 'The gateway has no connection to any instance',
    'gateway-busy': 'The gateway has too much to do: 503',
    refuse: 'The gateway does not accept the amount: 400',
    clocks: 'The machines do not share a clock, so there is no way from the vendor to show',
    old: 'Prices are 2 s old when they arrive',
    unheard: 'The gateway has not heard of any client yet',
    hang: 'The gateway takes a request and then says nothing',
    down: 'The gateway cuts every connection',
};

const COUNT = 5000;
const MOST = 50;
const MAX_BODY_BYTES = 4096;
const TIERS = [[1, 'Platinum'], [2, 'Gold'], [3, 'Silver'], [4, 'Bronze']];
const PATTERN = 'PGSBBSBBSBBSBGBSBBSBBSBBSBGBSBBSBBSBSBGBSBBSBBSBBB';
/** Something to look at, also names that would do harm if they were taken for HTML. */
const NAMES = { 5: 'Harbour & Sons', 6: 'Nordic Pension Fund of the Northern Municipalities and Partners', 7: '<b>Bold Capital</b>' };
const BANDS = [1_000_000, 5_000_000, 10_000_000, 25_000_000];
/** In ticks: the middle, and half the spread of the smallest size. */
const PAIRS = {
    EURUSD: [108_501, 2], GBPUSD: [127_300, 3], USDJPY: [155_120, 3], AUDUSD: [65_210, 3], USDCHF: [88_430, 4], USDCAD: [136_120, 4],
    EURGBP: [85_430, 4], EURJPY: [168_310, 6], EURCHF: [95_940, 5], EURAUD: [166_380, 9], GBPJPY: [197_460, 9], CHFJPY: [175_410, 11],
};
const FIELDS = ['clientId', 'pair', 'baseCurrency', 'side', 'amount', 'maxSpreadMilliBps', 'maxQuoteAgeMillis', 'maxResults'];

const tickUnits = (symbol) => (symbol.endsWith('JPY') ? 100_000 : 1000);
const CLIENTS = Array.from({ length: COUNT }, (_, i) => {
    const [tier, label] = TIERS['PGSB'.indexOf(PATTERN[i % PATTERN.length])];
    return { id: i + 1, name: NAMES[i + 1] ?? `${label} client ${i + 1}`, tier };
});

const between = (low, high) => Math.round(low + (high - low) * Math.random());
/** Mostly low, and now and then far above, as latencies are. */
const latency = (usual) => Math.round(usual * (0.8 + 0.4 * Math.random()) * (Math.random() < 0.05 ? 2 + 3 * Math.random() : 1));
const sleep = (millis) => new Promise((resolve) => { setTimeout(resolve, millis); });

export class MockRfq {
    #sequence = 90_000;
    #asked = 0;
    #revision = Date.now();

    constructor(faults = []) {
        this.faults = new Set(faults);
        this.server = createServer((request, response) => this.#handle(request, response));
    }

    listen(port) {
        return new Promise((resolve, reject) => {
            this.server.once('error', reject);
            this.server.listen(port, 'localhost', () => resolve(this.server.address().port));
        });
    }

    close() {
        this.server.closeAllConnections();
        this.server.close();
    }

    // --- What is answered, as a status and a body

    find(text) {
        const wanted = text.trim().toLowerCase();
        const all = this.faults.has('unheard') ? [] : CLIENTS;
        const matching = all.filter(({ id, name }) => String(id) === wanted || name.toLowerCase().includes(wanted));
        return [200, {
            total: all.length, matched: matching.length, tiers: TIERS.map(([id, label]) => ({ id, label })),
            pairs: Object.keys(PAIRS).map((symbol) => ({ symbol, tickUnits: tickUnits(symbol) })), clients: matching.slice(0, MOST),
        }];
    }

    quote(text) {
        let request;
        try {
            request = JSON.parse(text);
        } catch {
            return [400, { problems: [problem('Not valid JSON')] }];
        }
        const problems = this.faults.has('refuse') ? [problem('Refused by the mock', 'amount')] : problemsIn(request);
        if (problems.length > 0) {
            return [400, { problems }];
        }
        if (this.faults.has('gateway-busy')) {
            return [503, { problems: [problem('Too many requests are waiting already')] }];
        }
        if (this.faults.has('no-instance')) {
            return [504, { status: 'NO_ANSWER', attempts: 0, gatewayNanos: latency(300_000) }];
        }
        if (this.faults.has('no-answer')) {
            return [504, { status: 'NO_ANSWER', attempts: 2, gatewayNanos: 500_000_000 + latency(900_000) }];
        }
        return [200, this.#answer(request)];
    }

    #answer(request) {
        const fault = Object.keys(STATUS_FAULTS).find((name) => this.faults.has(name));
        const { status, reason = null, matches = [], attempts = this.faults.has('second') ? 2 : 1 } = fault ? STATUS_FAULTS[fault]
            : request.clientId < 1 || request.clientId > COUNT ? { status: 'UNKNOWN_CLIENT' } : this.#matches(request);
        const service = latency(2_000);
        const flight = latency(64_000);
        const roundTrip = flight + service + latency(80_000);
        for (const match of matches) {
            match.journey.answeringNanos = service;
            match.journey.flightNanos = flight;
            match.ageNanos = match.journey.shelfNanos + service + flight;
            match.journey = this.faults.has('clocks') ? null : match.journey;
        }
        return {
            status, reason, instance: this.faults.has('second') ? 2 : 1, clientId: request.clientId,
            clientRevision: status === 'UNKNOWN_CLIENT' || status === 'NOT_READY' ? 0 : this.#revision, attempts,
            gatewayNanos: roundTrip + latency(260_000) + (attempts > 1 ? 250_000_000 : 0) + (this.faults.has('slow') ? 1_500_000_000 : 0),
            roundTripNanos: roundTrip, serviceNanos: service, matches,
        };
    }

    #matches({ clientId, pair, baseCurrency, amount, maxSpreadMilliBps, maxResults }) {
        const { tier } = CLIENTS[clientId - 1];
        const band = BANDS.findIndex((volume) => volume >= amount);
        if (band < 0) {
            return { status: 'NO_MATCH', reason: 'AMOUNT' };
        }
        const all = Object.entries(PAIRS).filter(([symbol]) => (pair ? symbol === pair : !baseCurrency || symbol.startsWith(baseCurrency)))
            .map(([symbol, [middle, half]]) => {
                const units = tickUnits(symbol);
                const mid = middle + between(-4, 4);
                const wide = half * [1, 1.6, 2.4, 4][band] + tier * 2;
                const [bid, ask] = [Math.floor(mid - wide) * units, Math.ceil(mid + wide) * units];
                return {
                    pair: symbol, tickUnits: units, amount: BANDS[band], bid, ask, costMilliBps: Math.round((1e7 * (ask - bid)) / (ask + bid)),
                    sequence: ++this.#sequence, configRevision: this.#revision, ageNanos: 0,
                    journey: {
                        marketToEngineNanos: latency(62_000), pricingNanos: latency(3_500), throttleNanos: between(0, [0, 2, 8, 30, 90][tier] * 1e6),
                        toServiceNanos: latency(58_000), shelfNanos: this.faults.has('old') ? between(1.9e9, 2.1e9) : between(2e5, [0, 5, 20, 60, 180][tier] * 1e6),
                        answeringNanos: 0, flightNanos: 0,
                    },
                };
            });
        const fitting = all.filter(({ bid, ask }) => maxSpreadMilliBps === 0 || (2e7 * (ask - bid)) / (ask + bid) <= maxSpreadMilliBps);
        if (fitting.length === 0) {
            return { status: 'NO_MATCH', reason: 'SPREAD' };
        }
        return { status: 'QUOTED', matches: fitting.sort((one, other) => one.costMilliBps - other.costMilliBps).slice(0, maxResults) };
    }

    // --- HTTP

    async #handle(request, response) {
        const { pathname, searchParams } = new URL(request.url, 'http://localhost');
        const json = ([status, body]) => {
            response.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-cache' });
            response.end(JSON.stringify(body));
        };
        const isData = pathname === '/clients' || pathname === '/quotes';
        if (!ours(request)) {
            json([403, { problems: [problem('Only this service\'s own pages may ask')] }]);
        } else if (isData && this.faults.has('down')) {
            request.socket.destroy();
        } else if (pathname === '/') {
            response.writeHead(302, { Location: '/rfq/' }).end();
        } else if (pathname === '/clients') {
            json(request.method === 'GET' ? this.find(searchParams.get('find') ?? '') : [405, { problems: [problem('Only GET')] }]);
        } else if (pathname === '/quotes') {
            await this.#quotes(request, json);
        } else if (pathname.startsWith('/mock')) {
            this.#switch(pathname.split('/')[2], response);
        } else {
            await servePublic(response, pathname);
        }
    }

    async #quotes(request, json) {
        if (request.method !== 'POST') {
            json([405, { problems: [problem('Only POST')] }]);
            return;
        }
        if (!/^application\/json\b/.test(request.headers['content-type'] ?? '')) {
            json([415, { problems: [problem('Content-Type must be application/json')] }]);
            return;
        }
        let text = '';
        for await (const chunk of request) {
            if (text.length <= MAX_BODY_BYTES) {
                text += chunk;
            }
        }
        if (text.length > MAX_BODY_BYTES) {
            json([413, { problems: [problem(`At most ${MAX_BODY_BYTES} bytes`)] }]);
            return;
        }
        if (this.faults.has('hang')) {
            return;
        }
        const answer = this.quote(text);
        if (this.faults.has('uneven') && this.#asked++ % 2 === 0) {
            await sleep(400);
        }
        // What the gateway says it took, it takes.
        const { gatewayNanos = 0 } = answer[1];
        if (gatewayNanos > 1e7) {
            await sleep(gatewayNanos / 1e6);
        }
        json(answer);
    }

    #switch(what, response) {
        if (what in FAULTS && !this.faults.delete(what)) {
            this.faults.add(what);
        }
        if (what) {
            response.writeHead(303, { Location: '/mock' }).end();
        } else {
            response.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
            response.end(faultsPage(FAULTS, this.faults));
        }
    }
}

function problemsIn(request) {
    if (request === null || typeof request !== 'object' || Array.isArray(request)) {
        return [problem('Must be an object')];
    }
    const wrong = [...FIELDS.filter((field) => !(field in request)).map((field) => problem('Missing', field)),
        ...Object.keys(request).filter((field) => !FIELDS.includes(field)).map((field) => problem('Unknown field', field))];
    if (wrong.length > 0) {
        return wrong;
    }
    const whole = (field, low, high) => (Number.isSafeInteger(request[field]) && request[field] >= low && request[field] <= high ? []
        : [problem(`Must be a whole number from ${low} to ${high}`, field)]);
    const one = (field, isGood, text) => (isGood(request[field]) ? [] : [problem(text, field)]);
    return [
        ...whole('clientId', -(2 ** 31), 2 ** 31 - 1),
        ...one('pair', (pair) => pair === null || Object.hasOwn(PAIRS, pair), 'No such pair'),
        ...one('baseCurrency', (base) => base === null || (typeof base === 'string' && base.length === 3
            && Object.keys(PAIRS).some((symbol) => symbol.startsWith(base)) && request.pair === null), 'No such base currency, or not together with a pair'),
        ...one('side', (side) => ['BUY', 'SELL', 'TWO_WAY'].includes(side), 'Must be BUY, SELL or TWO_WAY'),
        ...whole('amount', 1, Number.MAX_SAFE_INTEGER), ...whole('maxSpreadMilliBps', 0, 2 ** 31 - 1),
        ...whole('maxQuoteAgeMillis', 0, 2 ** 31 - 1), ...whole('maxResults', 1, 10),
    ];
}

const problem = (text, field = null) => ({ field, text });

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
    const args = Object.fromEntries(process.argv.slice(2).map((arg) => arg.replace(/^--/, '').split('=')));
    const faults = (args.fault ?? '').split(',').filter(Boolean);
    const unknown = faults.find((fault) => !(fault in FAULTS));
    if (unknown) {
        console.error(`No fault "${unknown}". There are: ${Object.keys(FAULTS).join(', ')}`);
        process.exit(1);
    }
    const port = await new MockRfq(faults).listen(Number(args.port ?? 8093));
    console.log(`RFQ page on http://localhost:${port}/rfq/, faults on http://localhost:${port}/mock`);
}

// The clients' side of mock-control.mjs: 5,000 clients, two RFQ instances that get every change, and the answers of docs/RFQ.md.
import { FIELDS, GENERAL, RATE, problemsIn } from './public/control/clients/overlay.js';

const COUNT = 5000;
const MOST = 50;
const TIERS = [[1, 'Platinum', 1000], [2, 'Gold', 500], [3, 'Silver', 100], [4, 'Bronze', 50]];
/** As in StartingClients. */
const PATTERN = 'PGSBBSBBSBBSBGBSBBSBBSBBSBGBSBBSBBSBSBGBSBBSBBSBBB';
const LIMITS = {
    markupTicks: [-50, 200], skewTicks: [-100, 100], minSpreadTicks: [1, 5000], maxAmount: [1, Number.MAX_SAFE_INTEGER],
    maxRequestsPerSecond: [1, 10_000],
};
/** Something to look at, also names that would do harm if they were taken for HTML. */
const NAMES = { 5: 'Harbour & Sons', 6: 'Nordic Pension Fund of the Northern Municipalities and Partners', 7: '<b>Bold Capital</b>' };

const overlay = (values = {}) => ({ enabled: true, markupTicks: 0, skewTicks: 0, minSpreadTicks: 1, maxAmount: 25_000_000, ...values });

function startingClients(revision) {
    return Array.from({ length: COUNT }, (_, i) => {
        const [tier, label, rate] = TIERS['PGSB'.indexOf(PATTERN[i % PATTERN.length])];
        return {
            id: i + 1, name: NAMES[i + 1] ?? `${label} client ${i + 1}`, tier, revision, maxRequestsPerSecond: rate,
            general: overlay(), pairs: {},
        };
    });
}

export class MockClients {
    #revision = Date.now();
    #clients = startingClients(this.#revision);
    #listeners = new Set();
    #instances = [1, 2].map((instance) => ({ instance, revision: this.#revision, heard: Date.now(), clientCount: COUNT }));

    /** @param faults the set of those that are on, shared with the rest of the mock */
    constructor(faults, pairs) {
        Object.assign(this, { faults, pairs });
        this.#set(2, { general: overlay({ markupTicks: 3 }), pairs: { EURUSD: overlay({ markupTicks: -1, maxAmount: 10_000_000 }) } });
        this.#set(4, { general: overlay({ enabled: false }) });
        this.#set(6, { general: overlay({ skewTicks: -2 }), pairs: { USDJPY: overlay({ skewTicks: -2, enabled: false }) } });
        this.#set(8, { general: overlay({ markupTicks: -2, minSpreadTicks: 4 }) });
        this.#instances.forEach((each) => { each.revision = this.#revision; });
    }

    #client(id) {
        return this.#clients[id - 1];
    }

    #set(id, values) {
        this.#revision = Math.max(this.#revision + 1, Date.now());
        this.#clients[id - 1] = { ...this.#client(id), ...values, revision: this.#revision };
    }

    someoneElse(id) {
        const { general } = this.#client(id);
        this.#set(id, { general: { ...general, skewTicks: general.skewTicks > 90 ? 0 : general.skewTicks + 2 } });
    }

    // --- Who has what

    event() {
        const now = Date.now();
        const digest = (revision) => revision.toString(16).padStart(16, '0');
        return {
            time: now, clientCount: COUNT, digest: digest(this.#revision), revision: this.#revision,
            instances: this.faults.has('none') ? [] : this.#instances.map((each) => ({
                instance: each.instance, clientCount: each.clientCount, digest: digest(each.revision),
                revision: each.clientCount < COUNT ? null : each.revision, ready: each.clientCount === COUNT,
                live: each.revision === this.#revision && each.clientCount === COUNT && now - each.heard <= 3000,
                ageMillis: now - each.heard,
            })),
        };
    }

    broadcast() {
        for (const each of this.#instances) {
            if (each.instance === 2 && this.faults.has('gone')) {
                continue;
            }
            each.heard = Date.now() - Math.round(Math.random() * 400);
            if (each.instance === 2 && this.faults.has('behind')) {
                each.clientCount = 1260;
            } else {
                each.clientCount = Math.min(COUNT, each.clientCount + 1000);
                each.revision = this.#revision;
            }
        }
        if (this.faults.has('down')) {
            this.#listeners.forEach((listener) => listener.destroy());
        } else if (!this.faults.has('quiet')) {
            const text = `data: ${JSON.stringify(this.event())}\n\n`;
            this.#listeners.forEach((listener) => listener.write(text));
        }
    }

    join(response) {
        response.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' });
        response.write(`data: ${JSON.stringify(this.event())}\n\n`);
        this.#listeners.add(response);
        response.on('close', () => this.#listeners.delete(response));
    }

    // --- Requests, answered with a status and a body

    find(query) {
        const ids = query.get('ids');
        if (ids !== null && !/^\d{1,9}(,\d{1,9}){0,49}$/.test(ids)) {
            return [400, { problems: [problem('Must be 1 to 50 ids', null, null, 'ids')] }];
        }
        const text = (query.get('find') ?? '').trim().toLowerCase();
        const wanted = ids === null ? null : new Set(ids.split(',').map(Number));
        const matching = this.#clients.filter(({ id, name }) => (wanted ? wanted.has(id)
            : String(id) === text || name.toLowerCase().includes(text)));
        return [200, {
            total: COUNT, matched: matching.length, tiers: TIERS.map(([id, label]) => ({ id, label })), limits: LIMITS,
            pairs: this.pairs, clients: matching.slice(0, MOST),
        }];
    }

    change(text) {
        let changes;
        try {
            ({ changes } = JSON.parse(text));
        } catch {
            return [400, { problems: [problem('Not JSON')] }];
        }
        if (!Array.isArray(changes) || changes.length === 0) {
            return [400, { problems: [problem('No changes')] }];
        }
        const problems = this.faults.has('refuse') ? [problem('Refused by the mock', changes[0].id, null, 'skewTicks')]
            : changes.flatMap((each) => this.#problems(each));
        if (problems.length > 0) {
            return [400, { problems }];
        }
        if (this.faults.delete('conflict')) {
            this.someoneElse(changes[0].id);
        }
        const conflicts = changes.filter(({ id, basedOnRevision }) => this.#client(id).revision !== basedOnRevision)
            .map(({ id }) => ({ id, revision: this.#client(id).revision }));
        if (conflicts.length > 0) {
            return [409, { conflicts }];
        }
        this.#revision = Math.max(this.#revision + 1, Date.now());
        for (const { id, client } of changes) {
            this.#clients[id - 1] = { ...this.#client(id), ...client, revision: this.#revision };
        }
        return [200, { revision: this.#revision }];
    }

    #problems({ id, basedOnRevision, client }) {
        if (!this.#client(id)) {
            return [problem('No such client', id ?? null, null, 'id')];
        }
        if (!Number.isSafeInteger(basedOnRevision)) {
            return [problem('Missing', id, null, 'basedOnRevision')];
        }
        const wrong = [
            ...fieldsThatDiffer(client, [RATE.key, 'general', 'pairs']).map((field) => problem('Missing or unknown', id, null, field)),
            ...Object.entries({ [GENERAL]: client?.general, ...client?.pairs }).flatMap(([scope, values]) =>
                fieldsThatDiffer(values, ['enabled', ...FIELDS.map(({ key }) => key)])
                    .map((field) => problem('Missing or unknown', id, scope === GENERAL ? null : scope, field))),
            ...Object.keys(client?.pairs ?? {}).filter((symbol) => !this.pairs.some((pair) => pair.symbol === symbol))
                .map((symbol) => problem('No such pair', id, symbol)),
        ];
        return wrong.length > 0 ? wrong : problemsIn(client, LIMITS).map(({ scope, field, text }) =>
            problem(text, id, scope === GENERAL ? null : scope, field.key));
    }
}

const fieldsThatDiffer = (values, fields) => [...fields.filter((field) => values?.[field] === undefined),
    ...Object.keys(values ?? {}).filter((field) => !fields.includes(field))];

const problem = (text, client = null, pair = null, field = null) => ({ client, pair, field, text });

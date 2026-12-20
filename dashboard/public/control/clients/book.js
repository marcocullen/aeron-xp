// The clients this page knows, what it wants to change, and where each stands (docs/RFQ.md, sections Overlays and HTTP). No DOM
// here, so it can be tested.
import { parse, stepped } from '../fields.js';
import { Staging } from '../staging.js';
import { FIELDS, GENERAL, RATE, applied, differences, hasOwn, overlayOf, problemsIn, sameValues, switched, valueAt, withGeneral,
    withValueAt, withoutCopy } from './overlay.js';

/** How long we believe an accepted change over an answer that does not have it yet. */
const BELIEVE_MILLIS = 5000;
/** Each instance reports once a second. */
const SILENT_MILLIS = 3500;
/** A change should be in use before this: a report takes up to a second, and so does the message that tells us. */
const SLOW_MILLIS = 4000;

const KEY = new Map([RATE, ...FIELDS].map((field) => [field.key, field]));
const idOf = (scope, field) => `${scope}/${field.key}`;

class Client {
    /** What is set, with its revision. */
    config = null;
    /** What the edits were made on, and what it should become. Null when nothing is staged. */
    staged = null;
    /** What is typed in a field and is not a number, by scope and field. */
    typed = new Map();
    /** What the service said about the last attempt. */
    refused = [];
    /** Requests on their way that change this client. */
    inFlight = 0;
    believeUntil = 0;
    /** The pairs that the last pull of the whole client from this page switched off, next to the general setting. */
    pulledAlong = new Set();
    #targets = new Map();

    constructor({ id, name, tier }) {
        Object.assign(this, { id, name, tier });
    }

    get wanted() {
        return this.staged?.wanted ?? this.config;
    }

    /** Someone else changed the client under the staged edits. Not known while one of our own requests is on its way. */
    get conflicted() {
        return this.staged !== null && this.inFlight === 0 && this.staged.base.revision !== this.config.revision;
    }

    /** What a pull or resume is about: the whole client, or one pair. Always the same object for the same scope. */
    target(scope = GENERAL) {
        if (!this.#targets.has(scope)) {
            this.#targets.set(scope, new Target(this, scope));
        }
        return this.#targets.get(scope);
    }

    targets() {
        return [...this.#targets.values()];
    }

    /** Starts from a newer version if it comes to the same, or has the edits already. On or off is no conflict with an edit. */
    reconcile() {
        if (this.conflicted && (sameValues(this.staged.base, this.config) || sameValues(this.staged.wanted, this.config))) {
            this.rebase();
        }
    }

    /** Keeps the staged edits, on top of what is set now. */
    rebase() {
        if (this.staged) {
            this.want(applied(differences(this.staged.base, this.staged.wanted), this.config), this.config);
        }
    }

    /** The next pull of it may be for another reason. While one of ours is on its way, the pair is still on and still ours. */
    forgetWhatIsOn() {
        if (this.inFlight === 0) {
            this.pulledAlong = new Set([...this.pulledAlong].filter((symbol) => !overlayOf(this.config, symbol).enabled));
        }
    }

    want(wanted, base = this.staged?.base ?? this.config) {
        this.staged = differences(base, wanted).length === 0 ? null : { base, wanted };
    }
}

class Target {
    /**
     * A pull that no instance has confirmed, else null: its number, when the first of them was asked for, the revision we had by
     * then, and its own revision once the service took it.
     */
    pulling = null;

    constructor(client, scope) {
        this.client = client;
        this.scope = scope;
    }

    get config() {
        return this.client.config;
    }

    /** A request for one pair sends the whole client, so they are all in each other's way. */
    get inFlight() {
        return this.client.inFlight;
    }

    set inFlight(requests) {
        this.client.inFlight = requests;
    }
}

export class Book extends Staging {
    noun = 'client';
    total = 0;
    matched = 0;
    tiers = [];
    limits = null;
    symbols = [];
    /** What the last search found. */
    shown = [];
    /** The client in the ticket. */
    selected = null;
    /** Null until the first message. */
    live = null;
    #clients = new Map();

    cells() {
        return [...this.#clients.values()];
    }

    client(id) {
        return this.#clients.get(id);
    }

    tierLabel(id) {
        return this.tiers.find((tier) => tier.id === id)?.label ?? `Tier ${id}`;
    }

    // --- What the service says

    /** The answer to a search, or, if not `shown`, about clients we asked for by id. */
    ingest(found, shown = false) {
        this.tiers = found.tiers;
        this.limits = found.limits;
        this.symbols = found.pairs.map(({ symbol }) => symbol);
        const clients = found.clients.map((next) => this.#read(next));
        this.total = found.total;
        if (shown) {
            this.matched = found.matched;
            this.shown = clients;
            this.#forget();
        }
        this.#settle();
    }

    #read({ id, name, tier, ...config }) {
        let client = this.#clients.get(id);
        if (!client) {
            client = new Client({ id, name, tier });
            this.#clients.set(id, client);
        }
        // Answers come in any order. A service that was set back is believed in the end.
        const older = client.config && config.revision < client.config.revision
            && (this.now() < client.believeUntil || this.live?.revision >= client.config.revision);
        if (!older) {
            client.config = config;
        }
        client.reconcile();
        client.forgetWhatIsOn();
        return client;
    }

    /** Those that are not shown, and that we still need to know about. */
    others() {
        const shown = new Set(this.shown);
        return this.cells().filter((client) => !shown.has(client) && this.#isNeeded(client));
    }

    #isNeeded(client) {
        return client === this.selected || client.staged !== null || client.typed.size > 0 || client.inFlight > 0
            || client.targets().some((target) => target.pulling !== null)
            || this.log.some((entry) => entry.state === 'pending' && [...entry.waiting.keys()].some((each) => clientOf(each) === client));
    }

    #forget() {
        const needed = new Set([...this.shown, ...this.others()]);
        for (const client of this.cells()) {
            if (!needed.has(client)) {
                this.#clients.delete(client.id);
            }
        }
    }

    /** The message once a second. Returns false for one already seen, which a reconnect can repeat. */
    hear(event) {
        if (event.time === this.live?.time) {
            return false;
        }
        this.live = event;
        this.#settle();
        return true;
    }

    // --- Where things stand

    isSilent({ ageMillis }) {
        return ageMillis > SILENT_MILLIS;
    }

    /** Every instance that can be heard has every change up to this revision. 0 if there is none, or one that has not said so. */
    get inUse() {
        const heard = (this.live?.instances ?? []).filter((each) => !this.isSilent(each));
        return heard.length === 0 ? 0 : Math.min(...heard.map(({ revision }) => revision ?? 0));
    }

    /** As `{ level, text }`. */
    stateOfInstance(instance) {
        const { clientCount, ready, live, ageMillis } = instance;
        if (this.isSilent(instance)) {
            return { level: 'critical', text: `Not heard for ${Math.round(ageMillis / 1000)} s` };
        }
        if (!ready) {
            return { level: 'warning', text: `Getting the list: ${clientCount} of ${this.live.clientCount} clients` };
        }
        if (live) {
            return { level: 'good', text: 'Has everything' };
        }
        return instance.revision === null ? { level: 'warning', text: 'Lacks something, which is sent again within 5 s' }
            : { level: 'warning', text: 'Lacks the newest changes' };
    }

    /** The pairs that are off, though the client may be on. */
    pairsOff(client) {
        return this.symbols.filter((symbol) => !overlayOf(client.config, symbol).enabled);
    }

    isPending(client) {
        return client.config.revision > this.inUse;
    }

    /** While a pull is open, what we have may be from before someone resumed the client. */
    #isPulling(client, scope) {
        return client.targets().some((target) => target.pulling !== null
            && (scope === GENERAL || [GENERAL, scope].includes(target.scope)));
    }

    /** As `{ id, level, text }`, for the whole client or for one pair. Pending comes first: until then clients may have the old price. */
    stateOf(client, scope = GENERAL, streamLive = true) {
        const off = this.pairsOff(client);
        const allOff = scope === GENERAL ? off.length === this.symbols.length && !client.config.general.enabled : off.includes(scope);
        if (!streamLive) {
            return { id: 'stale', level: 'critical', text: 'Not live' };
        }
        if (this.isPending(client) || (allOff && this.#isPulling(client, scope))) {
            return { id: 'pending', level: 'warning', text: allOff ? 'Pulling' : 'Pending' };
        }
        if (allOff) {
            return { id: 'off', level: 'off', text: 'Off' };
        }
        if (scope !== GENERAL || off.length === 0) {
            return { id: 'live', level: 'good', text: 'Live' };
        }
        const on = this.symbols.length - off.length;
        return { id: 'part', level: 'off', text: client.config.general.enabled ? `${off.length} off` : `Only ${on} on` };
    }

    // --- Staging

    stage(client, scope, field, value) {
        if (this.sending) {
            return false;
        }
        client.typed.delete(idOf(scope, field));
        client.refused = [];
        const base = client.staged?.base ?? client.config;
        const next = withValueAt(client.wanted, scope, field, value);
        // Typed and taken back: the pair had no setting of its own, and is not to get one for that.
        client.want(scope === GENERAL || hasOwn(base, scope) ? next : withoutCopy(next, scope));
        return true;
    }

    /** Stages what is typed if it is a number, in or out of limits. Anything else is kept as typed, and stops a send. */
    type(client, scope, field, text) {
        const { value, problem } = parse(field, text);
        if (!problem) {
            return this.stage(client, scope, field, value);
        }
        if (!this.sending) {
            client.typed.set(idOf(scope, field), text);
        }
        return !this.sending;
    }

    typed(client, scope, field) {
        return client.typed.get(idOf(scope, field));
    }

    /** Whether a text means what the field is set to, as 0.30 and .3 do. */
    sameText(client, scope, field, text) {
        return this.typed(client, scope, field) === undefined ? parse(field, text).value === valueAt(client.wanted, scope, field)
            : this.typed(client, scope, field) === text;
    }

    step(client, scope, field, direction, coarse = false) {
        const overlay = field === RATE ? client.wanted : overlayOf(client.wanted, scope);
        return this.stage(client, scope, field, stepped(field, overlay, direction, coarse, this.limits));
    }

    /** The pair follows the setting for all pairs again. */
    useGeneral(client, symbol) {
        if (!this.sending) {
            FIELDS.forEach((field) => client.typed.delete(idOf(symbol, field)));
            client.refused = [];
            client.want(withGeneral(client.wanted, symbol));
        }
    }

    isStaged(client, scope, field) {
        return client.staged !== null && valueAt(client.staged.base, scope, field) !== valueAt(client.staged.wanted, scope, field);
    }

    /** Takes one edit back, for every client of a line of the summary. */
    drop({ scope, kind, field, cells }) {
        for (const client of this.sending ? [] : cells) {
            const { base, wanted } = client.staged;
            client.refused = [];
            client.want(applied(differences(base, wanted)
                .filter((each) => !(each.scope === scope && each.kind === kind && (kind !== 'value' || each.field === field))), base));
        }
    }

    discard(clients = this.cells()) {
        if (!this.sending) {
            for (const client of clients) {
                client.staged = null;
                client.typed.clear();
                client.refused = [];
            }
        }
    }

    /** What stops this client from being sent, as `{ scope, field, text }`. */
    problemsOf(client) {
        const typed = [...client.typed].map(([id, text]) => {
            const [scope, key] = id.split('/');
            return { scope, field: KEY.get(key), text: parse(KEY.get(key), text).problem };
        });
        return [...typed, ...problemsIn(client.wanted, this.limits)];
    }

    problems() {
        return this.cells().filter((client) => client.staged || client.typed.size > 0)
            .flatMap((client) => this.problemsOf(client).map((problem) => ({ cell: client, ...problem })));
    }

    /** The same edit on several clients is one line: that of `differences`, with their `cells`. */
    summary() {
        const lines = new Map();
        for (const client of this.stagedCells()) {
            for (const step of differences(client.staged.base, client.staged.wanted)) {
                const key = JSON.stringify([step.scope, step.kind, step.field.id, step.from, step.to]);
                const line = lines.get(key) ?? { ...step, cells: [] };
                line.cells.push(client);
                lines.set(key, line);
            }
        }
        return [...lines.values()];
    }

    // --- Sending. Edits go for clients, a pull or resume for targets.

    toChange({ cell, config }) {
        const { revision, ...client } = config;
        return { id: clientOf(cell).id, basedOnRevision: revision, client };
    }

    find({ id, client }) {
        return this.client(id ?? client);
    }

    whatIs({ client, pair, field }) {
        return [this.client(client)?.name ?? (client === null ? null : `Client ${client}`), pair, field].filter(Boolean);
    }

    catchUp(found) {
        this.ingest(found);
    }

    isOff({ client, scope }) {
        const off = this.pairsOff(client);
        return scope === GENERAL ? off.length === this.symbols.length && !client.config.general.enabled : off.includes(scope);
    }

    switched({ client, scope }, enabled) {
        return switched(client.config, scope, enabled);
    }

    toResume(targets) {
        return targets.filter(({ client, scope }) => client.inFlight === 0
            && (scope === GENERAL ? !client.config.general.enabled || this.pairsOff(client).length > 0
                : !overlayOf(client.config, scope).enabled));
    }

    /** The pairs that are off for another reason than the last pull of the whole client from this page. */
    offForAnotherReason(client) {
        return Object.keys(client.config.pairs).filter((symbol) => !client.config.pairs[symbol].enabled
            && !client.pulledAlong.has(symbol)).sort();
    }

    /** Every target whose pull failed, or is taking long. It stays one until every instance has confirmed it. */
    latePulls() {
        return this.cells().flatMap((client) => client.targets()).filter(({ pulling, inFlight }) => pulling !== null
            && ((inFlight === 0 && pulling.revision === null) || this.now() - pulling.since > SLOW_MILLIS));
    }

    begin(kind, cells) {
        if (kind === 'pull') {
            for (const { client, scope } of cells.filter((target) => target.scope === GENERAL)) {
                client.pulledAlong = new Set(Object.keys(client.config.pairs)
                    .filter((symbol) => client.config.pairs[symbol].enabled || client.pulledAlong.has(symbol)));
            }
        }
        const entry = this.open(kind, cells);
        for (const target of cells.filter((cell) => cell instanceof Target)) {
            if (kind === 'pull') {
                target.pulling = {
                    number: entry.number, since: target.pulling?.since ?? this.now(), seen: target.config.revision, revision: null,
                };
            }
        }
        return entry;
    }

    /** The service took it. `changes` are `{ cell, config }` as they were sent, with the revision they were based on. */
    accepted(entry, changes, revision) {
        for (const { cell, config } of changes) {
            const client = clientOf(cell);
            if (revision > client.config.revision) {
                client.config = { ...config, revision };
                client.believeUntil = this.now() + BELIEVE_MILLIS;
            }
            client.refused = [];
            if (entry.kind === 'resume') {
                // What was asked for after this resume stays.
                client.targets().filter(({ pulling }) => pulling?.number < entry.number).forEach((target) => { target.pulling = null; });
            }
            // Not if it went out on top of what someone else set. The trader still has to be shown that.
            if (client.staged?.base.revision === config.revision) {
                const { wanted, base } = client.staged;
                client.want(applied(differences(base, wanted), { ...config, revision }), { ...config, revision });
            }
        }
        this.#taken(entry, () => revision);
    }

    /** The pull is in place already: ours, when the answer was lost, or someone else's. */
    foundOff(entry) {
        this.#taken(entry, (cell) => cell.config.revision);
    }

    #taken(entry, revisionOf) {
        this.taken(entry, revisionOf);
        for (const target of entry.cells) {
            if (target.pulling?.number === entry.number) {
                target.pulling.revision = revisionOf(target);
            }
        }
        this.#end(entry);
        this.#settle();
    }

    failed(entry, text) {
        this.#end(entry);
        Object.assign(entry, { state: 'failed', text });
    }

    #end(entry) {
        for (const cell of entry.cells) {
            cell.inFlight--;
            clientOf(cell).reconcile();
            clientOf(cell).forgetWhatIsOn();
        }
    }

    #settle() {
        const { inUse } = this;
        for (const client of this.cells()) {
            for (const target of client.targets().filter((each) => each.pulling !== null && each.inFlight === 0)) {
                // What we had when it was asked for may be from before someone resumed it.
                const off = this.isOff(target) && !this.isPending(client) && client.config.revision > target.pulling.seen;
                if (off || (target.pulling.revision !== null && inUse >= target.pulling.revision)) {
                    target.pulling = null;
                }
            }
        }
        this.settleLog((cell, revision) => inUse >= revision);
    }
}

export const clientOf = (cell) => (cell instanceof Target ? cell.client : cell);

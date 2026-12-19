// What the desk has set, what it wants to change, and where each cell stands (docs/CONTROL.md, section 7). No DOM here, so it
// can be tested.
import { FIELD, FIELDS, check, parse, sameValues, stepped, valueOf, withValue } from './fields.js';
import { priceOf } from './price.js';

/** Every cell is sent at least this often, unless its interval is longer. */
const REFRESH_MILLIS = 1000;
const STALE_MARGIN_MILLIS = 1500;
const HOUSE_INTERVAL_MICROS = 250_000;
/** How long we believe an accepted change over a message that does not have it yet. */
const BELIEVE_MILLIS = 5000;
/** A change should be live long before this. */
export const SLOW_MILLIS = 3000;
/** A pull sooner. */
const LATE_PULL_MILLIS = 1000;
const MAX_LOG = 20;

export const isStale = (ageMillis, intervalMicros) =>
    ageMillis > Math.max(REFRESH_MILLIS, intervalMicros / 1000) + STALE_MARGIN_MILLIS;

/** The pairs a value can be copied to. A cross is a pair without the dollar. */
export const GROUPS = [
    { id: 'all', label: 'all pairs', has: () => true },
    { id: 'usd', label: 'dollar pairs', has: (symbol) => symbol.includes('USD') },
    { id: 'crosses', label: 'all crosses', has: (symbol) => !symbol.includes('USD') },
    ...['EUR', 'GBP', 'JPY', 'AUD', 'NZD', 'CAD', 'CHF'].map((currency) => ({
        id: currency, label: `${currency} crosses`, has: (symbol) => symbol.includes(currency) && !symbol.includes('USD'),
    })),
];

/** One pair for one tier. */
class Cell {
    config = null;
    liveRevision = null;
    quote = null;
    ageMillis = null;
    quotesPerSecond = 0;
    breakoutsPerSecond = 0;
    /** The configuration the edits were made on, and the new values by field id. Null when nothing is staged. */
    staged = null;
    /** What is typed in a field and is not a number, by field id. */
    typed = new Map();
    /** What the service said about the last attempt. */
    refused = [];
    /** Requests on their way that change this cell. */
    inFlight = 0;
    believeUntil = 0;
    /**
     * A pull that no engine has confirmed, else null: its number, when the first of them was asked for, and its revision once the
     * service took it.
     */
    pulling = null;

    constructor(pair, tier) {
        this.pair = pair;
        this.tier = tier;
    }

    /** What the cell is set to, with the staged edits. */
    get wanted() {
        let config = this.config;
        for (const [id, value] of this.staged?.values ?? []) {
            config = withValue(config, FIELD.get(id), value);
        }
        return config;
    }

    /** Someone else changed the cell under the staged edits. Not known while one of our own requests is on its way. */
    get conflicted() {
        return this.staged !== null && this.inFlight === 0 && this.staged.base.revision !== this.config.revision;
    }

    isStaged(id) {
        return this.staged?.values.has(id) ?? false;
    }

    /**
     * Drops edits that are in place already, and starts from a newer configuration if it says the same. Switching a cell on or
     * off is no conflict with its edits, which leave that as it is.
     */
    reconcile() {
        if (!this.conflicted) {
            return;
        }
        this.#dropWhatIsSet();
        if (this.staged && sameValues(this.staged.base, this.config)) {
            this.staged.base = this.config;
        }
    }

    /** Keeps the staged edits, on top of what the cell is set to now. */
    rebase() {
        this.#dropWhatIsSet();
        if (this.staged) {
            this.staged.base = this.config;
        }
    }

    #dropWhatIsSet() {
        for (const [id, value] of this.staged?.values ?? []) {
            if (valueOf(this.config, FIELD.get(id)) === value) {
                this.unstage(id);
            }
        }
    }

    unstage(id) {
        this.staged?.values.delete(id);
        if (this.staged?.values.size === 0) {
            this.staged = null;
        }
    }
}

export class Desk {
    time = 0;
    bandVolumes = [];
    tiers = [];
    limits = null;
    /** `{ symbol, tickUnits, market, cells }`, with the cells in the order of the tiers. */
    pairs = [];
    /** What was sent, newest first. */
    log = [];
    /** The staged edits are on their way, and cannot be changed until we know the answer. */
    sending = false;
    #bySymbol = new Map();
    /** Numbers what is sent, in the order in which the trader asked for it. Answers come in any order. */
    #asked = 0;
    /** What the last pull from this page switched off, and nobody has switched on since. */
    #lastPulled = new Set();

    constructor(now = Date.now) {
        this.now = now;
    }

    /** Returns false for a message already seen, which a reconnect can repeat. */
    ingest(message) {
        if (message.time === this.time) {
            return false;
        }
        this.time = message.time;
        this.bandVolumes = message.bandVolumes;
        this.tiers = message.tiers;
        this.limits = message.limits;
        this.pairs = message.pairs.map((next) => {
            let pair = this.#bySymbol.get(next.symbol);
            if (!pair) {
                pair = { symbol: next.symbol, cells: [] };
                this.#bySymbol.set(next.symbol, pair);
            }
            pair.tickUnits = next.tickUnits;
            pair.market = next.market;
            pair.cells = message.tiers.map(({ id }) => {
                const cell = pair.cells.find((each) => each.tier === id) ?? new Cell(pair, id);
                this.#read(cell, next.tiers.find((each) => each.tier === id));
                return cell;
            });
            return pair;
        });
        this.#settle();
        return true;
    }

    #read(cell, next) {
        const older = cell.config && next.config.revision < cell.config.revision && this.now() < cell.believeUntil;
        if (!older) {
            cell.config = next.config;
        }
        cell.liveRevision = next.liveRevision;
        cell.quote = next.quote;
        cell.ageMillis = next.ageMillis;
        cell.quotesPerSecond = next.quotesPerSecond;
        cell.breakoutsPerSecond = next.breakoutsPerSecond;
        cell.reconcile();
        this.#forgetIfOn(cell);
    }

    /** The next pull of it may be someone else's. While a pull of ours is on its way, it is still on and still ours. */
    #forgetIfOn(cell) {
        if (cell.config.enabled && cell.inFlight === 0) {
            this.#lastPulled.delete(cell);
        }
    }

    pair(symbol) {
        return this.#bySymbol.get(symbol);
    }

    cell(symbol, tier) {
        return this.pair(symbol)?.cells.find((cell) => cell.tier === tier);
    }

    cells() {
        return this.pairs.flatMap((pair) => pair.cells);
    }

    ofTier(id) {
        return this.cells().filter((cell) => cell.tier === id);
    }

    tierLabel(id) {
        return this.tiers.find((tier) => tier.id === id)?.label ?? `Tier ${id}`;
    }

    // --- Where things stand

    isPending(cell) {
        // Never heard from is not confirmed either: after a restart of the service, clients may have any price.
        return cell.liveRevision === null || cell.liveRevision < cell.config.revision;
    }

    /** As `{ id, level, text }`. Pending comes first: until a pull is confirmed, clients may still have the price. */
    stateOf(cell, streamLive = true) {
        if (!streamLive) {
            return { id: 'stale', level: 'critical', text: 'Stale' };
        }
        if (this.isPending(cell)) {
            return { id: 'pending', level: 'warning', text: cell.config.enabled ? 'Pending' : 'Pulling' };
        }
        if (this.isOld(cell)) {
            return { id: 'stale', level: 'critical', text: 'Stale' };
        }
        if (!cell.config.enabled) {
            return { id: 'off', level: 'off', text: 'Off' };
        }
        if (!cell.quote?.some(Boolean)) {
            return { id: 'none', level: 'none', text: 'No price' };
        }
        return { id: 'live', level: 'good', text: 'Live' };
    }

    /** Not heard from lately, or ever. */
    isOld(cell, streamLive = true) {
        return !streamLive || cell.ageMillis === null || isStale(cell.ageMillis, cell.config.intervalMicros);
    }

    isMarketOld(pair, streamLive = true) {
        return !streamLive || (pair.market !== null && isStale(pair.market.ageMillis, HOUSE_INTERVAL_MICROS));
    }

    /** The price of every band with the staged edits, as if the cell were on. Null when the market is not current. */
    preview(cell, streamLive = true) {
        if (!cell.pair.market?.quote || this.isMarketOld(cell.pair, streamLive)) {
            return null;
        }
        return priceOf(cell.pair.market.quote, { ...cell.wanted, enabled: true }, this.bandVolumes, cell.pair.tickUnits);
    }

    // --- Staging

    stage(cell, id, value) {
        if (this.sending) {
            return false;
        }
        cell.typed.delete(id);
        cell.refused = [];
        const base = cell.staged?.base ?? cell.config;
        if (valueOf(base, FIELD.get(id)) === value && valueOf(cell.config, FIELD.get(id)) === value) {
            cell.unstage(id);
        } else {
            cell.staged ??= { base, values: new Map() };
            cell.staged.values.set(id, value);
        }
        return true;
    }

    /** Stages what is typed if it is a number, in or out of limits. Anything else is kept as typed, and stops a send. */
    type(cell, id, text) {
        const { value, problem } = parse(FIELD.get(id), text);
        if (!problem) {
            return this.stage(cell, id, value);
        }
        if (!this.sending) {
            cell.typed.set(id, text);
        }
        return !this.sending;
    }

    /** Whether a text means what the field is set to, as 0.30 and .3 do. */
    sameText(cell, id, text) {
        const field = FIELD.get(id);
        return cell.typed.has(id) ? cell.typed.get(id) === text : parse(field, text).value === valueOf(cell.wanted, field);
    }

    step(cell, id, direction, coarse = false) {
        return this.stage(cell, id, stepped(FIELD.get(id), cell.wanted, direction, coarse, this.limits, this.bandVolumes));
    }

    unstage(cell, id) {
        if (!this.sending) {
            cell.typed.delete(id);
            cell.refused = [];
            cell.unstage(id);
        }
    }

    discard(cells = this.cells()) {
        if (!this.sending) {
            for (const cell of cells) {
                cell.staged = null;
                cell.typed.clear();
                cell.refused = [];
            }
        }
    }

    /** Stages one value on the same tier of a group of pairs. Returns how many cells it changes. */
    copy(cell, id, groupId) {
        const group = GROUPS.find((each) => each.id === groupId);
        const value = valueOf(cell.wanted, FIELD.get(id));
        let changed = 0;
        for (const pair of this.pairs.filter((each) => each !== cell.pair && group.has(each.symbol))) {
            const target = pair.cells.find((each) => each.tier === cell.tier);
            if (valueOf(target.wanted, FIELD.get(id)) !== value && this.stage(target, id, value)) {
                changed++;
            }
        }
        return changed;
    }

    stagedCells() {
        return this.cells().filter((cell) => cell.staged);
    }

    conflicts() {
        return this.cells().filter((cell) => cell.conflicted);
    }

    /** What stops this cell from being sent, as `{ field, text }`. */
    problemsOf(cell) {
        return [
            ...[...cell.typed].map(([id, text]) => ({ field: FIELD.get(id), text: parse(FIELD.get(id), text).problem })),
            ...check(cell.wanted, this.limits),
        ];
    }

    /** Every problem of a cell that has been edited, as `{ cell, field, text }`. */
    problems() {
        return this.cells().filter((cell) => cell.staged || cell.typed.size > 0)
            .flatMap((cell) => this.problemsOf(cell).map((problem) => ({ cell, ...problem })));
    }

    /** The same edit on several pairs is one line: `{ field, tier, from, to, cells }`. */
    summary() {
        const lines = new Map();
        for (const cell of this.stagedCells()) {
            for (const field of FIELDS.filter(({ id }) => cell.staged.values.has(id))) {
                const from = valueOf(cell.staged.base, field);
                const to = cell.staged.values.get(field.id);
                const key = [cell.tier, field.id, from, to].join();
                const line = lines.get(key) ?? { field, tier: cell.tier, from, to, cells: [] };
                line.cells.push(cell);
                lines.set(key, line);
            }
        }
        return [...lines.values()];
    }

    /** Why the staged edits cannot go now, in a word or two, or null. */
    whyNotSend(streamLive = true) {
        if (this.sending) {
            return 'Sending';
        }
        if (!streamLive) {
            return 'Not live';
        }
        if (this.conflicts().length > 0) {
            return 'Conflict';
        }
        if (this.problems().length > 0) {
            return 'Not valid';
        }
        return this.stagedCells().length === 0 ? 'Nothing staged' : null;
    }

    // --- Sending

    toPull(cells, streamLive = true) {
        // If we cannot be sure that a cell is off, it is pulled again. That costs nothing.
        return cells.filter((cell) => cell.config.enabled || this.isPending(cell) || cell.inFlight > 0 || !streamLive);
    }

    toResume(cells) {
        return cells.filter((cell) => !cell.config.enabled && cell.inFlight === 0);
    }

    /** Those that were off for another reason: before the last pull from this page, or by someone else. */
    notFromLastPull(cells) {
        return cells.filter((cell) => !this.#lastPulled.has(cell));
    }

    /** Every cell whose pull failed, or is taking long. It stays one until an engine has confirmed it. */
    latePulls() {
        return this.cells().filter(({ pulling, inFlight }) => pulling !== null
            && ((inFlight === 0 && pulling.revision === null) || this.now() - pulling.since > LATE_PULL_MILLIS));
    }

    /** A line in the log, and the cells marked as on their way. */
    begin(kind, cells) {
        const entry = { number: ++this.#asked, kind, cells, at: this.now(), state: 'sending', text: '', waiting: new Map() };
        this.log = [entry, ...this.log].slice(0, MAX_LOG);
        cells.forEach((cell) => { cell.inFlight++; });
        if (kind === 'pull') {
            this.#lastPulled = new Set(cells.filter((cell) => cell.config.enabled || this.#lastPulled.has(cell)));
            cells.forEach((cell) => {
                cell.pulling = { number: entry.number, since: cell.pulling?.since ?? this.now(), revision: null };
            });
        }
        return entry;
    }

    /** The service took it. `changes` are `{ cell, config }` as they were sent, with the revision they were based on. */
    accepted(entry, changes, revision) {
        for (const { cell, config } of changes) {
            if (revision > cell.config.revision) {
                cell.config = { ...config, revision };
                cell.believeUntil = this.now() + BELIEVE_MILLIS;
            }
            cell.refused = [];
            // Not a pull that was asked for after this resume.
            if (entry.kind === 'resume' && cell.pulling?.number < entry.number) {
                cell.pulling = null;
            }
            if (cell.staged) {
                for (const [id, value] of cell.staged.values) {
                    if (valueOf(config, FIELD.get(id)) === value) {
                        cell.unstage(id);
                    }
                }
                // Not if the pull went out on top of what someone else set. The trader still has to be shown that.
                if (cell.staged?.base.revision === config.revision) {
                    cell.staged.base = { ...config, revision };
                }
            }
        }
        this.#taken(entry, () => revision);
    }

    /** The pull is in place already, each cell at its own revision: ours, when the answer was lost, or someone else's. */
    foundOff(entry) {
        this.#taken(entry, (cell) => cell.config.revision);
    }

    /** Now each cell waits for an engine to confirm its revision. */
    #taken(entry, revisionOf) {
        entry.state = 'pending';
        for (const cell of entry.cells) {
            entry.waiting.set(cell, revisionOf(cell));
            if (cell.pulling?.number === entry.number) {
                cell.pulling.revision = revisionOf(cell);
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
        entry.cells.forEach((cell) => {
            cell.inFlight--;
            cell.reconcile();
            this.#forgetIfOn(cell);
        });
    }

    #settle() {
        for (const cell of this.cells().filter((each) => each.pulling !== null && each.inFlight === 0)) {
            const off = !cell.config.enabled && !this.isPending(cell);
            if (off || (cell.pulling.revision !== null && cell.liveRevision >= cell.pulling.revision)) {
                cell.pulling = null;
            }
        }
        for (const entry of this.log.filter((each) => each.state === 'pending')) {
            for (const [cell, revision] of entry.waiting) {
                if (cell.liveRevision !== null && cell.liveRevision >= revision) {
                    entry.waiting.delete(cell);
                }
            }
            if (entry.waiting.size === 0) {
                Object.assign(entry, { state: 'live', tookMillis: this.now() - entry.at });
            }
        }
    }
}

// Turns the stream of messages (docs/OBSERVATION.md, section 4) into what the page shows. No DOM here, so it can be tested.

export const HISTORY_MILLIS = 5 * 60 * 1000;
/** The service empties its last second after this long too. */
export const SILENT_MILLIS = 2000;
export const CLOCK_STEP_NANOS = 42;
/** With fewer samples than this beyond a percentile, the percentile is mostly luck. */
export const MIN_SAMPLES_BEYOND = 100;

const RATE_WINDOW_MILLIS = 4000;
/** A gap between messages longer than this is drawn as a gap, not joined up. */
const GAP_MILLIS = 2500;
const MAX_EVENTS = 50;

/** Counter labels are free-form, so a new one is judged by its words. */
const TROUBLE = /miss|drop|refus|reject|lost|fail|error|malformed|full|unknown|bad|outofrange|toomany|crossed|reset|connected|pressure/i;
/** Ordinary market events: a size that is crossed between sources, or that nobody offers, is simply not quoted. */
const NORMAL = new Set(['bandsCrossed', 'bandsMissing']);
export const isTrouble = (counter) => !NORMAL.has(counter) && TROUBLE.test(counter);

/** The desk's own view of the market. It is sent like a tier, and no client gets it. */
const HOUSE = 'House';
const TIER_COUNTERS = /^(sent|held|breakouts)[A-Z]/;
export const isPerTier = (counter) => TIER_COUNTERS.test(counter);

export const stageId = (stage) => stage.process + '|' + stage.key;
export const samplesBeyond = (count, percentile) => count * (1 - percentile / 100);
export const enoughSamples = (count, percentile) => Math.round(samplesBeyond(count, percentile)) >= MIN_SAMPLES_BEYOND;

export class Model {
    processes = new Map();
    /** One entry a message, oldest first, at most HISTORY_MILLIS of them. */
    history = [];
    events = [];
    stages = [];
    bounds = [];
    time = 0;

    /** Returns false for a message already seen, which a reconnect can repeat. */
    ingest(message) {
        if (message.time === this.time) {
            return false;
        }
        const boundsChanged = this.bounds.length > 0 && String(this.bounds) !== String(message.bucketUpperNanos);
        if (message.time < this.time || boundsChanged) {
            this.history = [];
            this.events = [];
            for (const process of this.processes.values()) {
                process.samples = [];
            }
        }
        this.time = message.time;
        this.bounds = message.bucketUpperNanos ?? [];

        const restarted = this.#readProcesses(message.processes ?? []);
        this.#readStages(message.stages ?? [], restarted);
        this.#remember();
        return true;
    }

    #readProcesses(incoming) {
        const restarted = new Set();
        for (const process of this.processes.values()) {
            process.before = process.state;
            process.state = 'gone';
            process.rates = {};
        }
        for (const next of incoming) {
            const counters = next.counters ?? {};
            const silentMillis = next.silentMillis ?? 0;
            const sample = { heard: this.time - silentMillis, counters, lost: next.lostRecords ?? 0 };
            let process = this.processes.get(next.name);
            if (!process) {
                process = { name: next.name, samples: [] };
                this.processes.set(next.name, process);
            }
            const last = process.samples.at(-1);
            if (last && wentDown(last, sample)) {
                process.samples = [];
                restarted.add(next.name);
                this.#event(`${next.name} restarted`);
            }
            if (process.before && process.before !== 'live' && silentMillis <= SILENT_MILLIS) {
                // Back again. A rate averaged over the silence would be neither what it was nor what it is.
                process.samples = [];
            }
            // silentMillis wobbles by a millisecond or so, and a repeat of the same totals is not a rate of zero.
            if (process.samples.length === 0 || sample.heard - process.samples.at(-1).heard > 100) {
                process.samples.push(sample);
            }
            while (process.samples.length > 2 && process.samples[1].heard <= sample.heard - RATE_WINDOW_MILLIS) {
                process.samples.shift();
            }
            process.kind = next.kind;
            process.silentMillis = silentMillis;
            process.state = silentMillis > SILENT_MILLIS ? 'silent' : 'live';
            process.counters = counters;
            process.lostRecords = sample.lost;
            process.rates = process.state === 'live' ? rates(process.samples) : {};
        }
        return restarted;
    }

    #readStages(incoming, restarted) {
        const before = new Map(this.stages.map((stage) => [stageId(stage), stage]));
        const reset = incoming.some((stage) => {
            const old = before.get(stageId(stage));
            return old && stage.sinceStart.count < old.sinceStart.count;
        });
        if (restarted.size === 0 && (reset || (incoming.length === 0 && this.stages.length > 0))) {
            this.#event('Observation service restarted');
        }
        this.stages = incoming;
    }

    #remember() {
        const stages = new Map();
        for (const stage of this.stages) {
            if (this.isLive(stage.process)) {
                const { count, p50, p99, p999 } = stage.lastSecond;
                stages.set(stageId(stage), { count, p50, p99, p999, buckets: stage.buckets });
            }
        }
        this.history.push({ time: this.time, stages, flow: this.flow() });
        const oldest = this.time - HISTORY_MILLIS;
        while (this.history[0].time < oldest) {
            this.history.shift();
        }
        this.events = this.events.filter((event) => event.time >= oldest);
    }

    #event(text) {
        this.events.push({ time: this.time, text });
        if (this.events.length > MAX_EVENTS) {
            this.events.shift();
        }
    }

    isLive(processName) {
        return this.processes.get(processName)?.state === 'live';
    }

    ofKind(kind) {
        return [...this.processes.values()].filter((process) => process.kind === kind);
    }

    stage(id) {
        return this.stages.find((stage) => stageId(stage) === id);
    }

    /** Messages a second on each link. Null is "we do not know", which is not zero. */
    flow() {
        const feeds = this.ofKind('feed-handler').filter((process) => process.state === 'live');
        const engines = this.ofKind('engine').filter((process) => process.state === 'live');
        return {
            vendor: sum(feeds.map((feed) => feed.rates.received)),
            feed: sum(feeds.map((feed) => sum([feed.rates.published, feed.rates.withdrawalsPublished]))),
            clients: sum(engines.map((engine) => this.clientQuotes(engine))),
            requests: sum(this.ofKind('rfq').map((instance) => instance.rates.requestsReceived)),
        };
    }

    /** What the engine does for each client tier a second, in the order it counts them. House is left out. */
    tiers(engine) {
        return Object.keys(engine.counters)
            .filter((label) => /^sent[A-Z]/.test(label) && label !== 'sent' + HOUSE)
            .map((label) => label.slice('sent'.length))
            .map((name) => ({
                name, sent: engine.rates['sent' + name], held: engine.rates['held' + name], breakouts: engine.rates['breakouts' + name],
            }));
    }

    /** Client quotes a second, without House. An engine without tiers counts the books taken, or failing that its samples. */
    clientQuotes(engine) {
        const tiers = this.tiers(engine);
        if (tiers.length > 0) {
            return sum(tiers.map((tier) => tier.sent));
        }
        if ('booksTaken' in engine.counters) {
            return engine.rates.booksTaken;
        }
        return this.stage(engine.name + '|total.tick-to-quote')?.lastSecond.count;
    }

    /** How many ticks go into one client quote: what the throttle and conflation do together. Null if there are none. */
    ticksPerClientQuote(engine) {
        const quotes = this.clientQuotes(engine);
        return quotes > 0 && engine.rates.received != null ? engine.rates.received / quotes : null;
    }

    /** Bucket counts of a stage added up over the last so many seconds, each of which is one message. */
    bucketsOver(id, seconds) {
        const total = new Array(this.bounds.length).fill(0);
        for (const entry of this.history.slice(-seconds)) {
            const stage = entry.stages.get(id);
            if (stage && entry.time > this.time - seconds * 1000 - 500) {
                stage.buckets.forEach((count, i) => { total[i] += count; });
            }
        }
        return total;
    }

    /** The stretches of history in which a stage was not being reported. */
    gaps(id) {
        const gaps = [];
        let from = null;
        let previous = null;
        for (const entry of this.history) {
            if (entry.stages.has(id)) {
                if (from !== null) {
                    gaps.push([from, entry.time - 1000]);
                    from = null;
                } else if (previous !== null && entry.time - previous > GAP_MILLIS) {
                    gaps.push([previous, entry.time - 1000]);
                }
            } else if (from === null) {
                from = previous ?? entry.time - 1000;
            }
            previous = entry.time;
        }
        if (from !== null) {
            gaps.push([from, this.time]);
        }
        return gaps;
    }

    /** What an operator should know now, worst first. @param more from elsewhere, put in their place among these */
    problems(more = []) {
        const problems = [...more];
        const add = (level, text) => problems.push({ level, text });
        for (const process of this.processes.values()) {
            if (process.state === 'gone') {
                add('critical', `${process.name} was here before and is no longer reported.`);
            } else if (process.state === 'silent') {
                add('critical', `${process.name} has been silent for ${Math.round(process.silentMillis / 1000)} s. `
                    + 'Its numbers are not current.');
            }
        }
        for (const [kind, name] of [['feed-handler', 'feed handler'], ['engine', 'engine']]) {
            if (this.ofKind(kind).length === 0) {
                add('warning', `No ${name} has been heard from yet.`);
            }
        }
        for (const process of this.processes.values()) {
            if (process.lostRecords > 0) {
                add('warning', `${process.name} lost ${process.lostRecords.toLocaleString('en')} timing records. They are `
                    + 'lost when it is busiest, so its latencies look better than they were.');
            }
        }
        const flow = this.flow();
        if (flow.vendor === 0) {
            add('warning', 'No ticks are arriving from the vendor.');
        }
        for (const engine of this.ofKind('engine')) {
            const received = engine.rates.received;
            if (flow.feed > 100 && received != null && received < flow.feed * 0.9) {
                add('warning', `${engine.name} receives fewer quotes than the feed handlers send.`);
            }
        }
        for (const process of this.processes.values()) {
            if (process.rates.notConnected > 0) {
                add('warning', `${process.name} has no engine to send to.`);
            }
            if (process.rates.clientNotConnected > 0) {
                add('warning', `${process.name} has nobody to send to on at least one stream: a tier without a client, or House without the control service.`);
            }
        }
        for (const event of this.events.filter((each) => each.time > this.time - 60_000)) {
            add('info', `${event.text} at ${new Date(event.time).toLocaleTimeString('en-GB')}.`);
        }
        const order = { critical: 0, warning: 1, info: 2 };
        return problems.sort((a, b) => order[a.level] - order[b.level]);
    }
}

function wentDown(before, after) {
    return after.lost < before.lost
        || Object.entries(after.counters).some(([name, total]) => total < before.counters[name]);
}

/** Each counter's rate since the oldest sample that has it. */
function rates(samples) {
    const last = samples.at(-1);
    const result = {};
    for (const [name, total] of Object.entries(last.counters)) {
        const first = samples.find((sample) => name in sample.counters);
        const seconds = (last.heard - first.heard) / 1000;
        if (seconds > 0.5) {
            result[name] = (total - first.counters[name]) / seconds;
        }
    }
    return result;
}

/** Adds what is known. Null when nothing is. */
export function sum(values) {
    const known = values.filter((value) => value != null);
    return known.length === 0 ? null : known.reduce((a, b) => a + b, 0);
}

// node --test dashboard/test/model.test.mjs
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { duration } from '../public/format.js';
import { HISTORY_MILLIS, Model, enoughSamples, isPerTier, isTrouble } from '../public/model.js';

const sample = () => JSON.parse(readFileSync(new URL('../sample-snapshot.json', import.meta.url)));

/** The sample message, so many seconds later, with the changes made to it. */
function message(second, change = () => {}) {
    const next = sample();
    next.time += second * 1000;
    for (const process of next.processes) {
        process.counters.received += second * 20_000;
        process.counters.published &&= process.counters.published + second * 20_000;
    }
    next.stages.forEach((stage) => { stage.sinceStart.count += second * 20_000; });
    change(next);
    return next;
}
const feed = (model) => model.processes.get('feed-handler-1');
const engine = (model) => model.processes.get('engine-1');

test('a rate needs two messages, and is unknown until then', () => {
    const model = new Model();
    model.ingest(message(0));
    assert.equal(model.flow().vendor, null);
    model.ingest(message(1));
    assert.equal(model.flow().vendor, 20_000);
});

test('a rate is over the time the process was heard, not the time of the message', () => {
    const model = new Model();
    model.ingest(message(0));
    model.ingest(message(2, (next) => {
        next.processes[0].silentMillis = 1120;
        next.processes[0].counters.received = 1_220_000;
    }));
    assert.equal(Math.round(feed(model).rates.received), 20_000);
});

test('a counter going down is a restart, never a negative rate', () => {
    const model = new Model();
    model.ingest(message(0));
    model.ingest(message(1));
    model.ingest(message(2, (next) => { next.processes[1].counters.received = 500; }));
    assert.equal(engine(model).rates.received, undefined);
    assert.match(model.events[0].text, /engine-1 restarted/);
});

test('a silent process has no rates, and leaves a gap rather than zeros', () => {
    const model = new Model();
    model.ingest(message(0));
    model.ingest(message(1));
    for (let second = 2; second < 8; second++) {
        model.ingest(message(second, (next) => { next.processes[1].silentMillis = second * 1000; }));
    }
    assert.equal(engine(model).state, 'silent');
    assert.equal(model.flow().clients, null);
    assert.equal(model.gaps('engine-1|total.tick-to-quote').length, 1);
    assert.equal(model.gaps('feed-handler-1|feed.map').length, 0);
    assert.equal(model.problems()[0].level, 'critical');
});

test('a process that disappears is remembered, and one never seen is asked for', () => {
    const model = new Model();
    model.ingest(message(0, (next) => { next.processes.pop(); }));
    assert.ok(model.problems().some(({ text }) => /No engine/.test(text)));
    model.ingest(message(1));
    model.ingest(message(2, (next) => { next.processes.pop(); }));
    assert.equal(engine(model).state, 'gone');
    assert.deepEqual(engine(model).rates, {});
    model.ingest(message(60));
    assert.deepEqual(engine(model).rates, {}, 'not averaged over the time it was away');
    model.ingest(message(61));
    assert.equal(engine(model).rates.received, 20_000);
});

/** Until Feature 31 the dashboard knows nothing of them. They must not disturb what it shows of the others. */
test('a process of a kind it does not know changes nothing for the pipeline', () => {
    const rfq = { name: 'rfq-1', kind: 'rfq', silentMillis: 100, lostRecords: 0 };
    const withRfq = (second) => message(second, (next) => {
        next.processes.push({ ...rfq, counters: { quotesReceived: second * 10_000, answeredQuoted: second * 100, answersDropped: 0 } });
        next.stages.push({ ...next.stages[0], process: 'rfq-1', key: 'rfq.answer', label: 'Answer a request' });
    });
    const plain = new Model();
    const model = new Model();
    for (const second of [0, 1, 2]) {
        plain.ingest(message(second));
        model.ingest(withRfq(second));
    }
    assert.deepEqual(model.flow(), plain.flow());
    assert.deepEqual(model.problems(), plain.problems());
    assert.deepEqual(model.events, []);
    const instance = model.processes.get('rfq-1');
    assert.equal(instance.state, 'live');
    assert.equal(instance.rates.answeredQuoted, 100);
    assert.deepEqual(model.tiers(instance), [], 'none of its counters looks like a tier\'s');
    assert.ok(model.stage('rfq-1|rfq.answer'));
});

test('client quotes are the books taken, or failing that the tick-to-quote samples', () => {
    const model = new Model();
    model.ingest(message(0, (next) => { next.processes[1].counters = {}; }));
    assert.equal(model.flow().clients, 20_000);
    model.ingest(message(1, (next) => { next.processes[1].counters = { booksTaken: 700 }; }));
    model.ingest(message(2, (next) => { next.processes[1].counters = { booksTaken: 1400, clientNotConnected: 3 }; }));
    assert.equal(Math.round(model.flow().clients), 700);
});

/** The engine with so many more of each, a second after the sample. */
const withTiers = (second, rates) => message(second, (next) => {
    for (const [label, perSecond] of Object.entries(rates)) {
        next.processes[1].counters[label] += second * perSecond;
    }
});

test('client quotes are those of the client tiers, without the House view', () => {
    const model = new Model();
    const rates = { booksTaken: 10_100, sentHouse: 100, heldHouse: 19_900, sentPlatinum: 7000, heldPlatinum: 13_000, breakoutsPlatinum: 1400, sentGold: 2500, sentSilver: 400, sentBronze: 100 };
    model.ingest(withTiers(0, rates));
    assert.equal(model.ticksPerClientQuote(engine(model)), null, 'not known yet');
    model.ingest(withTiers(1, rates));

    assert.equal(model.flow().clients, 10_000);
    assert.equal(model.ticksPerClientQuote(engine(model)), 2);
    const tiers = model.tiers(engine(model));
    assert.deepEqual(tiers.map((tier) => tier.name), ['Platinum', 'Gold', 'Silver', 'Bronze']);
    assert.deepEqual(tiers[0], { name: 'Platinum', sent: 7000, held: 13_000, breakouts: 1400 });
});

test('with no client quotes there are no ticks per client quote', () => {
    const model = new Model();
    model.ingest(message(0));
    model.ingest(message(1));
    assert.equal(model.ticksPerClientQuote(engine(model)), null);
});

test('holding a price back and repeating the settings is not trouble, a lost setting is', () => {
    for (const name of ['sentGold', 'heldGold', 'breakoutsHouse', 'configReceived', 'configNotNewer', 'configForwarded', 'readBoundReached', 'bandsMissing']) {
        assert.equal(isTrouble(name), false, name);
    }
    for (const name of ['configMalformed', 'configRefused', 'configRingFull', 'clientBackPressured']) {
        assert.equal(isTrouble(name), true, name);
    }
    assert.ok(isPerTier('heldGold') && isPerTier('breakoutsHouse') && !isPerTier('booksTaken'));
});

test('a counter that appears later has no rate until it is seen twice', () => {
    const model = new Model();
    model.ingest(message(0));
    model.ingest(message(1, (next) => { next.processes[0].counters.brandNew = 9; }));
    assert.equal(feed(model).rates.brandNew, undefined);
});

test('a missed stretch of messages is a gap, and a repeated message is ignored', () => {
    const model = new Model();
    model.ingest(message(0));
    assert.equal(model.ingest(message(0)), false);
    model.ingest(message(30));
    assert.equal(model.gaps('feed-handler-1|feed.map').length, 1);
});

test('ten seconds are ten messages, even when they come a little early', () => {
    const model = new Model();
    const next = message(0);
    for (let second = 0; second < 20; second++) {
        model.ingest({ ...next, time: next.time + second * 990 });
    }
    const one = next.stages[0].buckets.reduce((a, b) => a + b, 0);
    assert.equal(model.bucketsOver('feed-handler-1|feed.vendor-hop', 10).reduce((a, b) => a + b, 0), 10 * one);
    assert.equal(model.bucketsOver('feed-handler-1|feed.vendor-hop', 1).reduce((a, b) => a + b, 0), one);
});

test('history is bounded', () => {
    const model = new Model();
    const next = message(0);
    for (let second = 0; second < 1000; second++) {
        model.ingest({ ...next, time: next.time + second * 1000 });
    }
    assert.equal(model.history.length, HISTORY_MILLIS / 1000 + 1);
});

test('a percentile needs 100 samples beyond it', () => {
    assert.equal(enoughSamples(100_000, 99.9), true);
    assert.equal(enoughSamples(99_000, 99.9), false);
    assert.equal(enoughSamples(10_000_000, 99.999), true);
});

test('durations read well', () => {
    assert.deepEqual([0, 34, 999.7, 1026, 29_052, 999_900, 1_200_000].map(duration),
        ['0 ns', '34 ns', '1.00 µs', '1.03 µs', '29.1 µs', '1.00 ms', '1.20 ms']);
});

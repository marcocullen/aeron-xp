// node --test dashboard/test/control.test.mjs
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { Desk } from '../public/control/desk.js';
import { FIELD, FIELDS, check, parse, show, stepped, valueOf } from '../public/control/fields.js';
import { digits, priceBand, priceOf, priceText } from '../public/control/price.js';
import { Sender } from '../public/control/sender.js';
import { unusual } from '../public/control/unusual.js';

const sample = () => JSON.parse(readFileSync(new URL('../sample-desk.json', import.meta.url)));
const REVISION = 1797678000000;

/** A desk that has heard the sample message, with a clock to move by hand. */
function start(change = () => {}) {
    const clock = { millis: 1000 };
    const desk = new Desk(() => clock.millis);
    const message = sample();
    change(message);
    desk.ingest(message);
    /** The next message: the same, with changes. */
    const next = (millis, edit = () => {}) => {
        clock.millis += millis;
        message.time += millis;
        edit(message);
        desk.ingest(structuredClone(message));
    };
    return { desk, clock, message, next };
}
const inMessage = (message, pair, tier) =>
    message.pairs.find(({ symbol }) => symbol === pair).tiers.find((each) => each.tier === tier);
/** What someone else does. */
const change = (pair, tier, revision, values) => (message) => {
    const cell = inMessage(message, pair, tier);
    cell.config = { ...cell.config, ...values, revision };
};
const live = (message) => message.pairs.forEach((pair) => pair.tiers.forEach((cell) => { cell.liveRevision = cell.config.revision; }));

// --- Units

test('every value there is goes to text and back unchanged', () => {
    const ranges = [['skewTicks', -100, 100], ['maxSpreadTicks', 1, 5000], ['intervalMicros', 0, 20_000], ['breakoutMilliBps', 0, 20_000]];
    for (const [id, lowest, highest] of ranges) {
        for (let value = lowest; value <= highest; value++) {
            assert.deepEqual(parse(FIELD.get(id), show(FIELD.get(id), value)), { value }, `${id} ${value}`);
        }
    }
});

test('each field is shown in the trader\'s unit', () => {
    const shown = (id, ...values) => values.map((value) => show(FIELD.get(id), value));
    assert.deepEqual(shown('markupTicks.0', 0, 1, 35), ['0.0', '0.1', '3.5']);
    assert.deepEqual(shown('skewTicks', -3, 0, 12), ['-0.3', '0.0', '+1.2']);
    assert.deepEqual(shown('intervalMicros', 0, 5000, 2500, 60_000_000, 1), ['0', '5', '2.5', '60000', '0.001']);
    assert.deepEqual(shown('breakoutMilliBps', 50, 1000), ['0.05', '1']);
    assert.deepEqual(shown('maxVolume', 25_000_000, 1_500_000), ['25', '1.5']);
});

test('typing is read exactly, and only if it is a number in whole steps', () => {
    const skew = FIELD.get('skewTicks');
    assert.deepEqual(['0.3', '.3', '+0.30', '-0.3', '\u22120.3', ' 1 ', '-0'].map((text) => parse(skew, text).value),
        [3, 3, 3, -3, -3, 10, 0]);
    assert.ok(Object.is(parse(skew, '-0').value, 0), 'not minus zero');
    for (const text of ['', '.', '-', 'abc', '1e2', '1,5', '1.2.3', '0.35']) {
        assert.ok(parse(skew, text).problem, text);
    }
    // 0.29 * 1000 is 290.00000000000006 or so in floating point.
    assert.equal(parse(FIELD.get('breakoutMilliBps'), '0.29').value, 290);
    assert.equal(parse(FIELD.get('intervalMicros'), '1.005').value, 1005);
});

test('steps are even for pips, go by ratio for times, and stop at the limits', () => {
    const { desk } = start();
    const config = desk.cell('EURUSD', 2).config;
    const step = (id, direction, coarse, other = {}) =>
        stepped(FIELD.get(id), { ...config, ...other }, direction, coarse, desk.limits, desk.bandVolumes);
    assert.equal(step('skewTicks', -1), -1);
    assert.equal(step('skewTicks', 1, true), 10);
    assert.equal(step('skewTicks', 1, true, { skewTicks: 95 }), 100);
    assert.equal(step('intervalMicros', 1), 25_000);
    assert.equal(step('intervalMicros', -1), 5000);
    assert.equal(step('intervalMicros', 1, false, { intervalMicros: 60_000_000 }), 60_000_000);
    assert.equal(step('breakoutFloorMicros', 1, false, { breakoutFloorMicros: 10_000 }), 10_000, 'never above the interval');
    assert.equal(step('maxSpreadTicks', -1, false, { maxSpreadTicks: 10, minSpreadTicks: 5 }), 5, 'never below the minimum');
    assert.equal(step('maxVolume', -1), 10_000_000);
});

// --- The price

test('the rules give the prices of the sample message, yen included', () => {
    const message = sample();
    let compared = 0;
    for (const pair of message.pairs.filter(({ market }) => market)) {
        for (const cell of pair.tiers) {
            // GBPUSD for Gold has a new skew that is not live yet.
            const pending = cell.liveRevision < cell.config.revision;
            const config = pending ? { ...cell.config, skewTicks: 0 } : cell.config;
            const quote = priceOf(pair.market.quote, config, message.bandVolumes, pair.tickUnits);
            assert.deepEqual(quote.some(Boolean) ? quote : null, cell.quote, `${pair.symbol} ${cell.tier}`);
            compared++;
        }
    }
    assert.equal(compared, 12);
});

const config = (values = {}) => ({
    enabled: true, markupTicks: [0, 0, 0, 0], minSpreadTicks: 0, maxSpreadTicks: 500, skewTicks: 0, maxVolume: 25_000_000, ...values,
});
/** In ticks, for a tick of 1000. */
const ticks = (market, values) =>
    priceBand(market.map((each) => each * 1000), 0, config(values), 1_000_000, 1000)?.map((each) => each / 1000) ?? null;

test('skew moves both sides, either way', () => {
    assert.deepEqual(ticks([100, 102], { skewTicks: 3 }), [103, 105]);
    assert.deepEqual(ticks([100, 102], { skewTicks: -3 }), [97, 99]);
});

test('an odd spread is rounded outwards, never in the client\'s favour', () => {
    // The mid is 100.5: a spread of 2 is 99.5 to 101.5 before rounding.
    assert.deepEqual(ticks([100, 101], { minSpreadTicks: 2 }), [99, 102]);
    assert.deepEqual(ticks([100, 101], { minSpreadTicks: 3 }), [99, 102]);
    assert.deepEqual(ticks([100, 102], { minSpreadTicks: 5 }), [98, 104]);
    assert.deepEqual(ticks([100, 101], { minSpreadTicks: 2, skewTicks: -1 }), [98, 101]);
});

test('the maximum spread is checked before rounding', () => {
    assert.deepEqual(ticks([100, 101], { minSpreadTicks: 2, maxSpreadTicks: 2 }), [99, 102]);
    assert.equal(ticks([100, 103], { maxSpreadTicks: 2 }), null);
    assert.equal(ticks([100, 102], { markupTicks: [1, 0, 0, 0], maxSpreadTicks: 3 }), null);
});

test('no price for a crossed band, a missing one, a size that is too large, or a bid that is not positive', () => {
    assert.equal(ticks([102, 100]), null);
    assert.equal(priceBand(null, 0, config(), 1_000_000, 1000), null);
    assert.equal(priceBand([1000, 2000], 0, config(), 50_000_000, 1000), null);
    assert.equal(ticks([3, 4], { skewTicks: -3 }), null);
    assert.deepEqual(ticks([3, 4], { skewTicks: -2 }), [1, 2]);
    assert.deepEqual(priceOf(null, config(), [1_000_000], 1000), [null]);
    assert.deepEqual(priceOf([[1000, 2000]], config({ enabled: false }), [1_000_000], 1000), [null]);
});

test('a price is split where dealers split it', () => {
    assert.deepEqual(digits(108499000, 1000), { big: '1.08', pips: '49', tenth: '9' });
    assert.deepEqual(digits(14999800000, 100_000), { big: '149.', pips: '99', tenth: '8' });
    assert.equal(priceText(53810000, 1000), '0.53810');
});

// --- Where cells stand

test('each state is told apart', () => {
    const { desk, next } = start();
    const states = () => [['EURUSD', 1], ['GBPUSD', 2], ['USDJPY', 4], ['AUDUSD', 1]]
        .map(([pair, tier]) => desk.stateOf(desk.cell(pair, tier)).id);
    assert.deepEqual(states(), ['live', 'pending', 'off', 'pending']);
    next(5000, (message) => message.pairs.forEach((pair) => pair.tiers.forEach((cell) => { cell.ageMillis &&= 5000; })));
    assert.deepEqual(states(), ['stale', 'pending', 'stale', 'pending']);
    assert.equal(desk.stateOf(desk.cell('EURUSD', 1), false).id, 'stale', 'nothing is live when the stream is down');
    next(250, (message) => Object.assign(inMessage(message, 'EURUSD', 1), { quote: null, ageMillis: 3 }));
    assert.equal(states()[0], 'none');
});

test('a long interval is not staleness', () => {
    const { desk, next } = start();
    next(250, (message) => {
        const cell = inMessage(message, 'EURUSD', 1);
        cell.config.intervalMicros = 10_000_000;
        cell.ageMillis = 9000;
    });
    assert.equal(desk.stateOf(desk.cell('EURUSD', 1)).id, 'live');
});

test('a pull that is not live yet does not say off', () => {
    const { desk, next } = start();
    next(250, change('EURUSD', 1, REVISION + 9, { enabled: false }));
    assert.deepEqual(desk.stateOf(desk.cell('EURUSD', 1)), { id: 'pending', level: 'warning', text: 'Pulling' });
});

// --- Staging

test('a staged edit changes the preview and nothing else, and going back removes it', () => {
    const { desk } = start();
    const cell = desk.cell('EURUSD', 1);
    desk.type(cell, 'skewTicks', '0.3');
    assert.equal(cell.config.skewTicks, 0);
    assert.equal(cell.wanted.skewTicks, 3);
    assert.deepEqual(desk.preview(cell)[0], [108502000, 108504000]);
    assert.deepEqual(desk.summary().map(({ from, to }) => [from, to]), [[0, 3]]);
    desk.type(cell, 'skewTicks', '0');
    assert.equal(desk.stagedCells().length, 0);
});

test('no preview from a market that is missing or old', () => {
    const { desk, next } = start();
    desk.type(desk.cell('AUDUSD', 1), 'skewTicks', '0.3');
    assert.equal(desk.preview(desk.cell('AUDUSD', 1)), null);
    assert.equal(desk.preview(desk.cell('EURUSD', 1), false), null);
    next(250, (message) => { message.pairs[0].market.ageMillis = 9000; });
    assert.equal(desk.preview(desk.cell('EURUSD', 1)), null);
});

test('what is not a number is kept as typed, and stops the send', () => {
    const { desk } = start();
    const cell = desk.cell('EURUSD', 1);
    desk.type(cell, 'skewTicks', '0.3');
    desk.type(cell, 'skewTicks', '0.3x');
    assert.equal(cell.typed.get('skewTicks'), '0.3x');
    assert.equal(desk.whyNotSend(), 'Not valid');
    desk.type(cell, 'skewTicks', '0.4');
    assert.equal(desk.whyNotSend(), null);
});

test('limits come from the message, and two of them from another field', () => {
    const { desk } = start();
    const base = desk.cell('EURUSD', 3).config;
    const wrong = (values) => check({ ...base, ...values }, desk.limits).map(({ field, text }) => `${field.id}: ${text}`);
    assert.deepEqual(wrong({}), []);
    assert.deepEqual(wrong({ skewTicks: 101 }), ['skewTicks: At most +10.0 pips']);
    assert.deepEqual(wrong({ markupTicks: [6, 8, 201, 16] }), ['markupTicks.2: At most 20.0 pips']);
    assert.deepEqual(wrong({ minSpreadTicks: 501 }), ['maxSpreadTicks: At least 50.1 pips, the min spread']);
    assert.deepEqual(wrong({ minSpreadTicks: 0, maxSpreadTicks: 0 }), ['maxSpreadTicks: At least 0.1 pips']);
    assert.deepEqual(wrong({ intervalMicros: 4000 }), ['breakoutFloorMicros: At most 4 ms, the interval']);
    assert.deepEqual(wrong({ maxVolume: 999_999 }), ['maxVolume: At least 1 M']);
});

test('a value is copied to the same tier of a group', () => {
    const { desk } = start((message) => {
        for (const symbol of ['EURJPY', 'GBPJPY']) {
            message.pairs.push({ ...structuredClone(message.pairs[2]), symbol });
        }
        change('GBPJPY', 2, REVISION, { skewTicks: 3 })(message);
    });
    const cell = desk.cell('EURUSD', 2);
    desk.type(cell, 'skewTicks', '0.3');
    assert.equal(desk.copy(cell, 'skewTicks', 'JPY'), 1, 'GBPJPY has it already, and USDJPY is not a cross');
    assert.deepEqual(desk.stagedCells().map((each) => each.pair.symbol), ['EURUSD', 'EURJPY']);
    assert.equal(desk.summary()[0].cells.length, 2, 'one line for both');
    desk.copy(cell, 'skewTicks', 'all');
    assert.ok(desk.stagedCells().every((each) => each.tier === 2));
    desk.discard();
    assert.equal(desk.stagedCells().length, 0);
});

test('a copy that breaks a limit where it lands is found there', () => {
    const { desk } = start(change('GBPUSD', 2, REVISION, { maxSpreadTicks: 10 }));
    const cell = desk.cell('EURUSD', 2);
    desk.type(cell, 'minSpreadTicks', '2');
    desk.copy(cell, 'minSpreadTicks', 'usd');
    assert.deepEqual(desk.problems().map((each) => each.cell.pair.symbol), ['GBPUSD']);
});

// --- Other people

test('someone else\'s change under an edit is a conflict, to rebase or to drop', () => {
    const { desk, next } = start();
    const cell = desk.cell('EURUSD', 1);
    desk.type(cell, 'skewTicks', '0.3');
    next(250, change('EURUSD', 1, REVISION + 7, { minSpreadTicks: 4 }));
    assert.equal(cell.conflicted, true);
    assert.equal(desk.whyNotSend(), 'Conflict');
    cell.rebase();
    assert.equal(desk.whyNotSend(), null);
    assert.equal(cell.wanted.minSpreadTicks, 4, 'theirs is kept');
    assert.equal(cell.wanted.skewTicks, 3, 'and so is ours');
});

test('an edit that someone else has made already is done', () => {
    const { desk, next } = start();
    desk.type(desk.cell('EURUSD', 1), 'skewTicks', '0.3');
    next(250, change('EURUSD', 1, REVISION + 7, { skewTicks: 3 }));
    assert.equal(desk.stagedCells().length, 0);
});

// --- Sending

/** A service that gives these answers in turn, and remembers what it was asked. */
function service(desk, clock, ...answers) {
    const asked = [];
    const post = async (body, millis) => {
        asked.push(body);
        const answer = answers.shift();
        if (answer instanceof Error) {
            throw answer;
        }
        return typeof answer === 'function' ? answer(body, millis) : answer;
    };
    const newest = { message: null };
    const sender = new Sender(desk, post, async () => newest.message ?? Promise.reject(new Error('down')),
        { now: () => clock.millis, sleep: async (millis) => { clock.millis += millis; } });
    return { sender, asked, newest };
}
const ok = (revision) => ({ status: 200, body: { revision } });

test('everything staged goes as one request, whole configurations, and is pending until live', async () => {
    const { desk, clock, next } = start();
    const { sender, asked } = service(desk, clock, ok(REVISION + 50));
    desk.type(desk.cell('EURUSD', 1), 'skewTicks', '-0.3');
    desk.type(desk.cell('USDJPY', 2), 'intervalMicros', '50');
    await sender.send();
    assert.equal(asked.length, 1);
    const [first, second] = asked[0].changes;
    const { revision, ...values } = sample().pairs[0].tiers[0].config;
    assert.deepEqual(first, { pair: 'EURUSD', tier: 1, basedOnRevision: revision, config: { ...values, skewTicks: -3 } });
    assert.equal(second.config.intervalMicros, 50_000);
    assert.equal(desk.stagedCells().length, 0);
    assert.equal(desk.stateOf(desk.cell('EURUSD', 1)).id, 'pending');

    next(250);
    assert.equal(desk.cell('EURUSD', 1).config.skewTicks, -3, 'a message from before the change does not undo it');
    const arrive = (pair, tier, values2) => (message) => {
        change(pair, tier, REVISION + 50, values2)(message);
        live(message);
    };
    next(250, arrive('EURUSD', 1, { skewTicks: -3 }));
    assert.equal(desk.log[0].state, 'pending');
    assert.equal(desk.log[0].waiting.size, 1);
    next(250, arrive('USDJPY', 2, { intervalMicros: 50_000 }));
    assert.equal(desk.log[0].state, 'live');
    assert.equal(desk.log[0].tookMillis, 750);
});

test('a service that lost its clock is believed in the end', () => {
    const { desk, next } = start();
    const cell = desk.cell('EURUSD', 1);
    const entry = desk.begin('send', [cell]);
    desk.accepted(entry, [{ cell, config: cell.config }], REVISION + 50);
    next(1000);
    assert.equal(cell.config.revision, REVISION + 50);
    next(5000);
    assert.equal(cell.config.revision, REVISION);
});

const refusal = (status, pair, tier, field, text) => ({ status, body: { problems: [{ pair, tier, field, text }] } });
for (const [what, answer, said] of [
    ['a 400', refusal(400, 'EURUSD', 1, 'skewTicks', 'No'), /Refused \(400\). EURUSD Platinum skewTicks No/],
    ['a 403 about nothing in particular', refusal(403, null, null, null, 'Not you'), /Refused \(403\). Not you/],
    ['a 413 that is not JSON', { status: 413, body: null }, /Refused \(413\)/],
    ['a 500', { status: 500, body: null }, /may or may not/],
    ['no answer', new Error('timeout'), /may or may not/],
    ['a 200 without a revision', { status: 200, body: {} }, /may or may not/],
]) {
    test(`after ${what} everything staged is still there`, async () => {
        const { desk, clock } = start();
        const { sender } = service(desk, clock, answer);
        desk.type(desk.cell('EURUSD', 1), 'skewTicks', '0.3');
        await sender.send();
        assert.equal(desk.log[0].state, 'failed');
        assert.match(desk.log[0].text, said);
        assert.equal(desk.cell('EURUSD', 1).wanted.skewTicks, 3);
        assert.equal(desk.whyNotSend(), null, 'and can be sent again');
    });
}

test('a 409 fetches what changed and shows the conflict', async () => {
    const { desk, clock, message } = start();
    const { sender, newest } = service(desk, clock,
        { status: 409, body: { conflicts: [{ pair: 'EURUSD', tier: 1, revision: REVISION + 7 }] } });
    desk.type(desk.cell('EURUSD', 1), 'skewTicks', '0.3');
    desk.type(desk.cell('GBPUSD', 1), 'skewTicks', '0.3');
    newest.message = { ...structuredClone(message), time: message.time + 100 };
    change('EURUSD', 1, REVISION + 7, { skewTicks: 5 })(newest.message);
    await sender.send();
    assert.deepEqual(desk.conflicts().map((cell) => cell.pair.symbol), ['EURUSD']);
    assert.equal(desk.stagedCells().length, 2);
    assert.equal(desk.cell('EURUSD', 1).config.skewTicks, 5);
});

test('nothing can be edited while it is being sent', async () => {
    const { desk, clock } = start();
    const cell = desk.cell('EURUSD', 1);
    const { sender } = service(desk, clock, () => {
        assert.equal(desk.stage(cell, 'skewTicks', 9), false);
        desk.discard();
        return ok(REVISION + 50);
    });
    desk.type(cell, 'skewTicks', '0.3');
    await sender.send();
    assert.equal(cell.config.skewTicks, 3);
});

// --- Pulling

test('a pull leaves staged edits out, keeps them, and is no conflict of ours', async () => {
    const { desk, clock, next } = start();
    const cell = desk.cell('EURUSD', 1);
    const { sender, asked } = service(desk, clock, ok(REVISION + 50));
    desk.type(cell, 'skewTicks', '0.3');
    await sender.pull(desk.pair('EURUSD').cells);
    assert.equal(asked[0].changes.length, 4);
    assert.ok(asked[0].changes.every((each) => each.config.enabled === false && each.config.skewTicks === 0));
    next(250, (message) => {
        message.pairs[0].tiers.forEach((each) => { each.config = { ...each.config, enabled: false, revision: REVISION + 50 }; });
    });
    assert.equal(cell.conflicted, false);
    assert.equal(cell.wanted.skewTicks, 3);
    assert.equal(cell.wanted.enabled, false, 'a later send does not resume it');
});

test('a pull goes on after a conflict and a dropped connection, on top of what others set', async () => {
    const { desk, clock, message } = start();
    const { sender, asked, newest } = service(desk, clock, new Error('cut'),
        { status: 409, body: { conflicts: [{ pair: 'EURUSD', tier: 1, revision: REVISION + 7 }] } }, ok(REVISION + 50));
    const cell = desk.cell('EURUSD', 1);
    desk.type(cell, 'skewTicks', '0.3');
    const pulling = sender.pull([cell]);
    newest.message = { ...structuredClone(message), time: message.time + 100 };
    change('EURUSD', 1, REVISION + 7, { minSpreadTicks: 4 })(newest.message);
    await pulling;
    assert.equal(asked.length, 3);
    assert.equal(asked[2].changes[0].basedOnRevision, REVISION + 7);
    assert.equal(asked[2].changes[0].config.minSpreadTicks, 4);
    assert.equal(desk.log[0].state, 'pending');
    assert.equal(cell.conflicted, true, 'the trader has not seen their change yet');
});

test('a pull gives up in the end and says so, but not on a refusal it cannot change', async () => {
    const { desk, clock } = start();
    const cells = desk.pair('EURUSD').cells;
    const { sender, asked } = service(desk, clock, ...Array.from({ length: 100 }, () => new Error('down')));
    await sender.pull(cells);
    assert.ok(asked.length > 10);
    assert.equal(desk.log[0].state, 'failed');
    assert.equal(cells[0].inFlight, 0);
    const other = service(desk, clock, { status: 400, body: {} });
    await other.sender.pull(cells);
    assert.equal(other.asked.length, 1);
});

/** Waits as long as it is told to, and gets nothing. */
const hang = (clock) => (_, millis) => {
    clock.millis += millis;
    throw new Error('timeout');
};

test('a pull whose request hangs is tried again within seconds', async () => {
    const { desk, clock } = start();
    const { sender, asked } = service(desk, clock, hang(clock), ok(REVISION + 50));
    const from = clock.millis;
    await sender.pull([desk.cell('EURUSD', 1)]);
    assert.equal(asked.length, 2);
    assert.ok(clock.millis - from < 2000);
    assert.equal(desk.log[0].state, 'pending');
});

test('a pull that was taken after we stopped waiting is seen, and is no conflict with staged edits', async () => {
    const { desk, clock, message } = start();
    const { sender, asked, newest } = service(desk, clock, hang(clock));
    const cell = desk.cell('EURUSD', 1);
    desk.type(cell, 'skewTicks', '0.3');
    newest.message = { ...structuredClone(message), time: message.time + 100 };
    change('EURUSD', 1, REVISION + 7, { enabled: false })(newest.message);
    await sender.pull([cell]);
    assert.equal(asked.length, 1);
    assert.equal(desk.log[0].state, 'pending');
    assert.equal(desk.log[0].waiting.get(cell), REVISION + 7);
    assert.equal(cell.conflicted, false);
    assert.equal(cell.wanted.skewTicks, 3);
});

test('every pull that failed stays until an engine has confirmed it', async () => {
    const { desk, clock, next } = start();
    const [one, other] = [desk.cell('EURUSD', 1), desk.cell('GBPUSD', 1)];
    const { sender } = service(desk, clock, { status: 400, body: {} }, { status: 400, body: {} }, ok(REVISION + 50));
    await sender.pull([one]);
    await sender.pull([other]);
    assert.deepEqual(desk.latePulls(), [one, other]);
    await sender.pull(desk.latePulls());
    const off = (pair) => (message) => {
        change(pair, 1, REVISION + 50, { enabled: false })(message);
        inMessage(message, pair, 1).liveRevision = REVISION + 50;
    };
    next(2000, off('EURUSD'));
    assert.deepEqual(desk.latePulls(), [other], 'taken, and still not confirmed');
    next(250, off('GBPUSD'));
    assert.deepEqual(desk.latePulls(), []);
});

test('a cell never heard from is not confirmed, on or off', () => {
    const { desk } = start(change('AUDUSD', 1, REVISION, { enabled: false }));
    const cell = desk.cell('AUDUSD', 1);
    assert.deepEqual(desk.stateOf(cell), { id: 'pending', level: 'warning', text: 'Pulling' });
    assert.equal(desk.stateOf(desk.cell('AUDUSD', 2)).text, 'Pending');
    assert.equal(desk.isOld(cell), true);
});

test('a resume that is refused leaves the alarm of the pull, and one that is taken ends it', async () => {
    const { desk, clock, next } = start();
    const cell = desk.cell('EURUSD', 1);
    const { sender } = service(desk, clock, ok(REVISION + 50), { status: 400, body: {} }, ok(REVISION + 60));
    await sender.pull([cell]);
    next(3000, change('EURUSD', 1, REVISION + 50, { enabled: false }));
    assert.deepEqual(desk.latePulls(), [cell]);
    await sender.resume([{ cell, config: cell.config }]);
    assert.equal(desk.log[0].state, 'failed');
    assert.deepEqual(desk.latePulls(), [cell], 'clients may still have the price');
    await sender.resume([{ cell, config: cell.config }]);
    assert.deepEqual(desk.latePulls(), []);
});

test('a pull found in place is live when each cell is, at a revision of its own', async () => {
    const { desk, clock, message, next } = start();
    const { sender, newest } = service(desk, clock, hang(clock));
    const cells = desk.pair('EURUSD').cells.slice(0, 2);
    const off = (message2) => [1, 2].forEach((tier) => change('EURUSD', tier, REVISION + 10 * tier, { enabled: false })(message2));
    newest.message = { ...structuredClone(message), time: message.time + 100 };
    off(newest.message);
    await sender.pull(cells);
    assert.equal(desk.log[0].state, 'pending');
    assert.deepEqual(cells.map((cell) => cell.config.revision), [REVISION + 10, REVISION + 20]);
    next(250, (message2) => {
        off(message2);
        live(message2);
    });
    assert.equal(desk.log[0].state, 'live');
});

/** Every way in which so many requests can begin, in order, and end, in any order: [[0, 'begin'], [1, 'begin'], [0, 'end'], ...]. */
function interleavings(count, begun = 0, open = [], soFar = []) {
    if (begun === count && open.length === 0) {
        return [soFar];
    }
    const next = begun < count ? interleavings(count, begun + 1, [...open, begun], [...soFar, [begun, 'begin']]) : [];
    return next.concat(...open.map((each) =>
        interleavings(count, begun, open.filter((other) => other !== each), [...soFar, [each, 'end']])));
}

const product = (choices, count) => (count === 0 ? [[]]
    : product(choices, count - 1).flatMap((some) => choices.map((choice) => [...some, choice])));

test('the alarm of a pull ends when it is confirmed, or by a resume that began after it and was taken, in every order', () => {
    // Lost: the service took it, and we never heard.
    const requests = ['pull', 'resume'].flatMap((kind) => ['taken', 'refused', 'lost'].map((outcome) => ({ kind, outcome })));
    let tried = 0;
    for (const actions of [...product(requests, 2), ...product(requests, 3)]) {
        for (const events of interleavings(actions.length)) {
            const { desk, clock, next } = start(change('EURUSD', 1, REVISION, { enabled: actions[0].kind === 'pull' }));
            const cell = desk.cell('EURUSD', 1);
            const name = events.map(([i, what]) => `${what} ${i} ${actions[i].kind} ${actions[i].outcome}`).join(', ');
            const when = (i, what) => events.findIndex(([j, each]) => j === i && each === what);
            // A pull tries again until it is last. A resume is only taken if nothing came before it.
            const atService = actions.map((action, i) => ({ ...action, i, at: when(i, action.kind === 'pull' ? 'end' : 'begin') }))
                .filter(({ outcome }) => outcome !== 'refused').sort((one, other) => one.at - other.at);
            const revisionOf = (i) => REVISION + 10 * (1 + atService.findIndex((action) => action.i === i));
            const lastPull = actions.findLastIndex(({ kind }) => kind === 'pull');

            const entries = [];
            let ended = lastPull < 0;
            events.forEach(([i, what], step) => {
                const { kind, outcome } = actions[i];
                if (what === 'begin') {
                    entries[i] = desk.begin(kind, [cell]);
                } else if (outcome === 'taken') {
                    desk.accepted(entries[i], [{ cell, config: { ...cell.config, enabled: kind === 'resume' } }], revisionOf(i));
                    ended ||= kind === 'resume' && i > lastPull;
                } else {
                    desk.failed(entries[i], 'No');
                }
                clock.millis += 2000;
                const pulls = events.slice(0, step + 1).some(([j, each]) => each === 'begin' && j === lastPull);
                if (pulls) {
                    assert.equal(desk.latePulls().length, ended ? 0 : 1, `${name}: after step ${step}`);
                }
            });

            const final = atService.at(-1);
            const on = (final?.kind ?? (actions[0].kind === 'pull' ? 'resume' : 'pull')) === 'resume';
            next(10_000, (message) => {
                change('EURUSD', 1, REVISION + 10 * atService.length, { enabled: on })(message);
                live(message);
            });
            const confirmed = !on || actions[lastPull]?.outcome === 'taken';
            assert.equal(desk.latePulls().length, ended || confirmed ? 0 : 1, `${name}: after the engine`);
            tried++;
        }
    }
    assert.equal(tried, 36 * 3 + 216 * 15);
});

// --- Resuming

const asSeen = (cells) => cells.map((cell) => ({ cell, config: cell.config }));

test('only what was asked about is resumed, and only if nobody has changed it', async () => {
    const { desk, clock, next } = start((message) => {
        change('EURUSD', 1, REVISION, { enabled: false })(message);
        change('EURUSD', 2, REVISION, { enabled: false })(message);
    });
    const { sender, asked } = service(desk, clock, ok(REVISION + 50));
    const seen = asSeen(desk.toResume(desk.pair('EURUSD').cells));
    next(250, (message) => {
        change('EURUSD', 2, REVISION + 7, { enabled: false, skewTicks: 5 })(message);
        change('EURUSD', 3, REVISION + 7, { enabled: false })(message);
    });
    assert.equal(await sender.resume(seen), 1);
    assert.deepEqual(asked[0].changes.map(({ tier, config: { enabled } }) => [tier, enabled]), [[1, true]]);
});

test('what the last pull did not switch off is known', async () => {
    const { desk, clock } = start();
    const { sender } = service(desk, clock, ok(REVISION + 50));
    const { cells } = desk.pair('USDJPY');
    assert.deepEqual(desk.notFromLastPull(desk.toResume(cells)), [cells[3]], 'nothing was pulled from here yet');
    await sender.pull(cells, false);
    const off = desk.toResume(cells);
    assert.equal(off.length, 4);
    assert.deepEqual(desk.notFromLastPull(off), [cells[3]], 'it was off before, though pulled again');
});

for (const who of ['we', 'they']) {
    test(`a cell that ${who} resumed after our pull, and someone else pulled, is not called ours`, async () => {
        const { desk, clock, next } = start();
        const { sender } = service(desk, clock, ok(REVISION + 50), ok(REVISION + 60));
        const { cells } = desk.pair('EURUSD');
        await sender.pull(cells);
        next(250, (message) => [1, 2, 3, 4].forEach((tier) => change('EURUSD', tier, REVISION + 50, { enabled: false })(message)));
        assert.deepEqual(desk.notFromLastPull(cells), []);
        if (who === 'we') {
            // Their pull comes before any message could show it on.
            await sender.resume(asSeen([cells[0]]));
        } else {
            next(250, change('EURUSD', 1, REVISION + 60, { enabled: true }));
        }
        next(250, change('EURUSD', 1, REVISION + 70, { enabled: false }));
        assert.deepEqual(desk.notFromLastPull(desk.toResume(cells)), [cells[0]]);
    });
}

test('a staged edit never switches a cell on, whatever is copied', async () => {
    const { desk, clock } = start();
    const { sender, asked } = service(desk, clock, ok(REVISION + 50));
    desk.type(desk.cell('EURUSD', 4), 'skewTicks', '0.3');
    desk.copy(desk.cell('EURUSD', 4), 'skewTicks', 'all');
    await sender.send();
    assert.equal(asked[0].changes.find(({ pair }) => pair === 'USDJPY').config.enabled, false);
    assert.ok(FIELDS.every(({ key }) => key !== 'enabled'));
});

test('a cell that looks off is pulled too, until the service has really switched it off', async () => {
    const { desk, clock, message, next } = start();
    const cell = desk.cell('USDJPY', 4);
    const was = cell.config.revision;
    assert.equal(desk.stateOf(cell).text, 'Off');
    // Someone resumed it, and the first message we get is still from before that.
    const conflict = { status: 409, body: { conflicts: [{ pair: 'USDJPY', tier: 4, revision: was + 7 }] } };
    let meanwhile;
    const { sender, asked, newest } = service(desk, clock, conflict, () => {
        meanwhile = desk.stateOf(cell).text;
        newest.message = { ...structuredClone(message), time: message.time + 200 };
        change('USDJPY', 4, was + 7, { enabled: true })(newest.message);
        return conflict;
    }, ok(was + 9));
    newest.message = { ...structuredClone(message), time: message.time + 100 };
    await sender.pull([cell]);
    assert.deepEqual(asked.map(({ changes: [{ basedOnRevision, config }] }) => [basedOnRevision, config.enabled]),
        [[was, false], [was, false], [was + 7, false]]);
    assert.equal(meanwhile, 'Pulling');
    assert.equal(desk.stateOf(cell).text, 'Pulling');
    next(250, (later) => {
        change('USDJPY', 4, was + 9, { enabled: false })(later);
        live(later);
    });
    assert.equal(desk.stateOf(cell).text, 'Off');
});

test('off in an old message is no answer to a pull', async () => {
    const at = (revision) => ({ status: 409, body: { conflicts: [{ pair: 'USDJPY', tier: 4, revision }] } });
    // The message is as old as what we have, or has their pull but not the resume after it.
    for (const [first, inMessageBy] of [[new Error('cut'), 0], [at(REVISION + 7), 3]]) {
        const { desk, clock, message } = start();
        const cell = desk.cell('USDJPY', 4);
        const { sender, asked, newest } = service(desk, clock, first, ok(REVISION + 9));
        newest.message = { ...structuredClone(message), time: message.time + 100 };
        change('USDJPY', 4, cell.config.revision + inMessageBy, { enabled: false })(newest.message);
        await sender.pull([cell]);
        assert.equal(asked.length, 2);
        assert.equal(desk.log[0].waiting.get(cell), REVISION + 9);
    }
});

test('a failed pull of a cell that looks off stays an alarm until a newer message', async () => {
    const { desk, clock, next } = start();
    const cell = desk.cell('USDJPY', 4);
    const { sender } = service(desk, clock, { status: 400, body: {} }, ok(REVISION + 50));
    await sender.pull([cell]);
    await sender.pull([desk.cell('EURUSD', 1)]);
    assert.ok(desk.latePulls().includes(cell), 'another pull that was taken says nothing about this one');
    next(250);
    assert.ok(!desk.latePulls().includes(cell));
});

// --- A second look

test('large changes are unusual, ordinary ones are not', () => {
    const found = (edits) => {
        const { desk } = start();
        for (const [id, text] of Object.entries(edits)) {
            desk.type(desk.cell('EURUSD', 4), id, text);
        }
        return unusual(desk).map(({ text }) => text);
    };
    assert.deepEqual(found({ 'markupTicks.0': '3.5', skewTicks: '1', intervalMicros: '25', breakoutMilliBps: '0' }), []);
    assert.deepEqual(found({ 'markupTicks.0': '3.6' }), ['Markup 1M from 1.5 pips to 3.6 pips']);
    assert.deepEqual(found({ skewTicks: '-1.1' }), ['Skew from 0.0 pips to -1.1 pips']);
    assert.deepEqual(found({ breakoutMilliBps: '5' }), ['Breakout from 0.5 bps to 5 bps']);
    assert.deepEqual(found({ breakoutFloorMicros: '0', intervalMicros: '0' }),
        ['Interval from 100 ms to 0 ms', 'Breakout floor from 20 ms to 0 ms']);
    assert.deepEqual(found({ maxVolume: '10' }), ['No price any more for 25M']);
    assert.deepEqual(found({ maxSpreadTicks: '3' }), ['No price any more for 1M, 5M, 10M, 25M']);
});

test('a price through the market, and very many cells, are unusual', () => {
    const { desk } = start();
    desk.type(desk.cell('EURUSD', 1), 'skewTicks', '0.5');
    assert.match(unusual(desk)[0].text, /through the market/);
    const many = start((message) => {
        message.pairs = Array.from({ length: 10 }, (_, i) => ({ ...structuredClone(message.pairs[0]), symbol: `AAA00${i}` }));
    }).desk;
    many.cells().slice(0, 28).forEach((cell) => many.type(cell, 'skewTicks', '0.1'));
    assert.deepEqual(unusual(many), []);
    many.cells().forEach((cell) => many.type(cell, 'skewTicks', '0.1'));
    assert.deepEqual(unusual(many).map(({ text }) => text), ['Changes 40 cells at once']);
});

test('the worst comes first, and the same on many pairs is one line', () => {
    const { desk } = start();
    desk.type(desk.cell('EURUSD', 4), 'markupTicks.0', '9');
    desk.copy(desk.cell('EURUSD', 4), 'markupTicks.0', 'all');
    desk.type(desk.cell('USDJPY', 1), 'skewTicks', '5');
    desk.type(desk.cell('GBPUSD', 1), 'maxVolume', '10');
    const lines = unusual(desk);
    assert.match(lines[0].text, /through the market/);
    assert.deepEqual(lines[0].cells, [desk.cell('USDJPY', 1)]);
    assert.match(lines[1].text, /No price any more/);
    assert.deepEqual(lines.slice(2).map(({ cells }) => cells.length).sort(), [1, 4]);
});

test('a cell that is off is looked at as if it were on', () => {
    const { desk } = start();
    desk.type(desk.cell('USDJPY', 4), 'skewTicks', '10');
    assert.match(unusual(desk)[0].text, /through the market/);
    assert.ok(desk.preview(desk.cell('USDJPY', 4))[0]);
});

test('every field of a configuration can be edited, but for on and off', () => {
    const { revision, enabled, ...values } = sample().pairs[0].tiers[0].config;
    assert.deepEqual([...new Set(FIELDS.map(({ key }) => key))].sort(), Object.keys(values).sort());
    assert.ok(FIELDS.every((field) => valueOf(values, field) !== undefined));
});

// The page that asks for quotes without its DOM: what is asked, which answer counts, how old a price is, and where time went.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { addressOf } from '../public/ports.js';
import { age, ageText, keyOf, outcomeOf, placeOf, row } from '../public/rfq/answer.js';
import { Asker, elapsed, postTo, summary } from '../public/rfq/asker.js';
import { points } from '../public/rfq/chart.js';
import { journeyOf, roundTrip, roundTripInWords, shares } from '../public/rfq/parts.js';
import { headline } from '../public/rfq/headline.js';
import { amountText, baseCurrencies, idIn, parseAmount, parseSpread, question, read } from '../public/rfq/request.js';

const sample = JSON.parse(readFileSync(new URL('../sample-rfq.json', import.meta.url)));
const [EURUSD] = sample.answer.matches;

// --- What is asked

test('an amount is read as a dealer writes it, and never rounded', () => {
    const good = { '10M': 10_000_000, '2.5m': 2_500_000, '500k': 500_000, '1 bn': 1e9, '10,000,000': 10_000_000, ' 7 ': 7, '0.000001m': 1,
        '1.10M': 1_100_000, '9007199254740991': Number.MAX_SAFE_INTEGER };
    for (const [text, value] of Object.entries(good)) {
        assert.deepEqual(parseAmount(text), { value }, text);
    }
    for (const text of ['', 'ten', '0', '0m', '-5', '1.5', '1.0000001m', '1,5', '10,00,000', '1e6', '9007199254740992', '9999999999bn', '10mm']) {
        assert.ok(parseAmount(text).problem, text);
    }
});

test('a spread is in bps, and empty is no limit', () => {
    assert.deepEqual(['', '1.5', '0.001', '12'].map((text) => parseSpread(text).value), [0, 1500, 1, 12_000]);
    for (const text of ['0', '0.0005', '-1', 'x', '3000000000']) {
        assert.ok(parseSpread(text).problem, text);
    }
});

const form = { client: { id: 2, name: 'Gold client 2' }, about: 'base:EUR', side: 'SELL', amount: '10M', spread: '', count: '3' };

test('the form gives the request of the sample, and a pair and a base currency never go together', () => {
    assert.deepEqual(read(form), { request: sample.request, problems: {} });
    const { request } = read({ ...form, about: 'pair:EURUSD' });
    assert.deepEqual([request.pair, request.baseCurrency], ['EURUSD', null]);
    const any = read({ ...form, about: 'any' }).request;
    assert.deepEqual([any.pair, any.baseCurrency], [null, null]);
});

test('a client is picked by the address only if it names one', () => {
    assert.deepEqual(['#2', '#99999', '', '#', '#x', '#-1', '#1.5', '#2/3'].map(idIn), [2, 99_999, null, null, null, null, null, null]);
});

test('each mistake is said at its field', () => {
    assert.deepEqual(Object.keys(read({ ...form, client: null, amount: 'x', spread: 'y' }).problems).sort(), ['amount', 'client', 'spread']);
});

test('the question in words', () => {
    assert.equal(question(sample.request, 'Gold client 2'), 'Gold client 2 sells 10M EUR, against anything');
    assert.equal(question({ ...sample.request, pair: 'EURUSD', baseCurrency: null, side: 'BUY', maxSpreadMilliBps: 1500 }, 'A'),
        'A buys 10M EURUSD, at most 1.5 bps wide');
    assert.equal(question({ ...sample.request, baseCurrency: null, side: 'TWO_WAY', amount: 1234 }, 'A'), 'A wants both sides for 1,234 of any base currency');
    assert.deepEqual([1_000_000, 2_500_000, 500_000, 999].map(amountText), ['1M', '2.5M', '0.5M', '999']);
    assert.deepEqual(baseCurrencies([{ symbol: 'EURUSD' }, { symbol: 'USDJPY' }, { symbol: 'EURGBP' }]), ['EUR', 'USD']);
});

// --- What comes back

test('every status and reason has words of its own', () => {
    const titles = new Set();
    const say = (body, status = 200) => {
        const outcome = outcomeOf({ status, body });
        assert.ok(outcome.title && outcome.level, JSON.stringify(body));
        assert.doesNotMatch(`${outcome.title} ${outcome.text}`, /undefined|null|[A-Z]{4,}_/);
        titles.add(`${outcome.title} ${outcome.text}`);
        return outcome;
    };
    const base = { ...sample.noMatch, reason: null };
    const all = [...['AMOUNT', 'CLIENT', 'AGE', 'SPREAD', null].map((reason) => ({ ...base, reason })),
        ...['AMOUNT', 'PAIR', 'SIDE', null].map((reason) => ({ ...base, status: 'BAD_REQUEST', reason })),
        ...['NO_PRICE', 'UNKNOWN_CLIENT', 'NOT_READY', 'BUSY'].map((status) => ({ ...base, status }))];
    for (const body of all) {
        const outcome = say(body);
        assert.equal(outcome.kind, body.status);
        assert.equal(outcome.answer, body, 'the round trip can be shown');
    }
    for (const attempts of [0, 1, 2]) {
        assert.equal(say({ ...sample.noAnswer, attempts }, 504).kind, 'NO_ANSWER');
    }
    assert.equal(titles.size, all.length + 3);
    assert.equal(say(sample.answer).title, '2 matches, best first');
    assert.equal(say({ ...sample.answer, matches: [EURUSD] }).title, 'One match');
});

test('what is not an answer is never taken for one', () => {
    const kind = (status, body) => outcomeOf({ status, body }).kind;
    assert.equal(kind(503, { problems: [{ field: null, text: 'Too many' }] }), 'GATEWAY_BUSY');
    assert.equal(kind(503, null), 'GATEWAY_BUSY');
    assert.equal(outcomeOf({ failed: 'unreachable' }).kind, 'DOWN');
    assert.notEqual(outcomeOf({ failed: 'timeout' }).title, outcomeOf({ failed: 'unreachable' }).title);
    for (const [status, body] of [[200, null], [200, {}], [200, { status: 'constructor', matches: [] }], [200, { status: 'QUOTED', matches: [] }],
        [404, null], [502, { problems: [{ text: 'cannot be shown' }] }], [504, null], [400, { problems: [] }], [200, { status: 'NEW', matches: [] }]]) {
        assert.equal(kind(status, body), 'STRANGE', `${status} ${JSON.stringify(body)}`);
    }
    const refused = outcomeOf({ status: 400, body: { problems: [{ field: 'maxSpreadMilliBps', text: 'A' }, { field: 'other', text: 'B' }] } });
    assert.deepEqual(refused.problems, { spread: 'A' });
    assert.equal(refused.text, 'A. B');
});

test('the side asked for is the one the client pays or gets', () => {
    assert.deepEqual(['BUY', 'SELL', 'TWO_WAY'].map((side) => row(EURUSD, side).asked), [['ask'], ['bid'], ['bid', 'ask']]);
    const shown = row(EURUSD, 'SELL');
    assert.deepEqual([shown.bidText, shown.askText, shown.spread, shown.spreadBps, shown.amount], ['1.08496', '1.08506', '1.0', '0.922', '10M']);
    assert.equal(row({ ...EURUSD, tickUnits: 100_000, bid: 15_512_300_000, ask: 15_512_900_000 }, 'BUY').bidText, '155.123');
});

test('the spread in the table can be asked for as the limit, and gives the same match', () => {
    for (const ask of [108_506_000, 108_509_000, 108_519_000]) {
        const { spreadBps } = row({ ...EURUSD, ask }, 'SELL');
        const limit = parseSpread(spreadBps).value;
        const spread = (2e7 * (ask - EURUSD.bid)) / (ask + EURUSD.bid);
        assert.ok(limit >= spread && limit < spread + 1, spreadBps);
    }
});

test('the match that was picked is found again when the order changes, and by its size too', () => {
    const large = { ...EURUSD, amount: 25_000_000 };
    const [, EURGBP] = sample.answer.matches;
    assert.equal(placeOf(null, [EURUSD, EURGBP]), 0);
    assert.equal(placeOf(keyOf(EURGBP), [EURUSD, EURGBP]), 1);
    assert.equal(placeOf(keyOf(EURGBP), [EURGBP, EURUSD]), 0);
    assert.equal(placeOf(keyOf(large), [EURUSD, EURGBP, large]), 2);
    assert.equal(placeOf(keyOf(large), [EURUSD, EURGBP]), 0, 'gone, so the best one');
    assert.equal(placeOf(null, []), 0);
});

test('a price gets older by itself, and says when it is stale', () => {
    const at = (millis) => age(EURUSD.ageNanos, 410_000, millis + 2.41);
    assert.deepEqual([0, 900, 996, 997, 2400, 2500, 60_000].map((millis) => at(millis).state),
        ['fresh', 'fresh', 'fresh', 'old', 'old', 'stale', 'stale']);
    assert.equal(Math.round(at(0).nanos), EURUSD.ageNanos + 2_000_000, 'the way to the browser is in it, and the time in the gateway is not');
    assert.equal(age(5, 1e6, 0.5).nanos, 5, 'a coarse clock makes nothing younger');
    assert.deepEqual([0, 99e6, 100e6, 2.49e9, 59.99e9, 60e9, 7200e9].map(ageText), ['0.0 s', '0.0 s', '0.1 s', '2.4 s', '59.9 s', '1 min', '2 h']);
});

test('after the machine has slept, or its clock was set, a price is at least as old as either clock says', () => {
    const then = { fine: 1000, wall: 1_000_000 };
    assert.equal(elapsed(then, { fine: 1300, wall: 1_000_300 }), 300);
    assert.equal(elapsed(then, { fine: 1300, wall: 4_600_300 }), 3_600_300, 'the fine clock stood still');
    assert.equal(elapsed(then, { fine: 1300, wall: 0 }), 300, 'set back');
    assert.equal(elapsed(then, { fine: 900, wall: 0 }), 0);
    assert.equal(age(0, 0, elapsed(then, { fine: 1300, wall: 4_600_300 })).state, 'stale');
});

// --- Where the time went

test('the parts of a round trip add up, and the browser gets the blame it deserves', () => {
    const trip = roundTrip(3_000_000, sample.answer);
    assert.deepEqual(trip.parts.map(({ id, nanos }) => [id, nanos]),
        [['browser', 2_590_000], ['gateway', 259_000], ['aeron', 148_900], ['service', 2_100]]);
    assert.equal(trip.parts.reduce((sum, { nanos }) => sum + nanos, 0), 3_000_000);
    assert.match(roundTripInWords(trip), /^The browser takes 86% of it, by far the largest part\. .* waits 151 µs\.$/);
});

test('when the browser is not the largest part, it says which one is', () => {
    const second = roundTrip(253_000_000, { ...sample.answer, attempts: 2, gatewayNanos: 250_410_000 });
    assert.match(roundTripInWords(second), /not the browser's: 99% went by in the gateway/);
    assert.match(second.parts[1].about, /wait for the instance asked first/);
    // A coarse clock can make the whole shorter than a part of it.
    const coarse = roundTrip(400_000, sample.answer);
    assert.equal(coarse.browser, 0);
    assert.equal(coarse.whole, 410_000);
});

test('the way from the vendor adds up to the age of the market, with the two waits apart', () => {
    const way = journeyOf(EURUSD.journey);
    assert.equal(way.parts.length, 7);
    assert.equal(way.whole, Object.values(EURUSD.journey).reduce((sum, each) => sum + each, 0));
    assert.equal(way.waits, 2_400_000 + 1_250_000);
    assert.equal(way.flight, way.whole - way.waits);
    assert.deepEqual(way.parts.filter(({ wait }) => wait).map(({ id }) => id), ['throttleNanos', 'shelfNanos']);
    assert.equal(journeyOf(null), null);
});

test('a bar is to scale, also with nothing in it', () => {
    assert.deepEqual(shares([{ nanos: 1 }, { nanos: 3 }, { nanos: -5 }]), [25, 75, 0]);
    assert.deepEqual(shares([{ nanos: 0 }, { nanos: 0 }]), [0, 0]);
});

// --- Asking

/** A gateway that answers when told, and a clock that moves when told. */
function start() {
    const asked = [];
    const timers = [];
    const post = (request) => new Promise((resolve) => {
        asked.push({ request, answer: (reply = { status: 200, body: sample.answer }) => resolve({ wholeNanos: 3e6, ...reply }) });
    });
    let time = 0;
    const pass = (millis) => { time += millis; };
    const asker = new Asker(post, () => {}, {
        later: (act, millis) => timers.push({ act, millis }), cancel: (id) => { if (id) { timers[id - 1] = null; } }, now: () => ({ fine: time, wall: time }),
    });
    /** Lets what has been answered get through, then fires the timers. */
    const settle = () => new Promise((resolve) => { setImmediate(resolve); });
    const fire = () => {
        const due = timers.filter(Boolean);
        timers.fill(null);
        due.forEach(({ act }) => act());
        return due.map(({ millis }) => millis);
    };
    return { asker, asked, settle, fire, pass };
}
const ask = (text) => ({ request: text });

test('a late answer to an older question does not replace a newer one', async () => {
    const { asker, asked, settle } = start();
    asker.ask(ask('old'));
    asker.ask(ask('new'));
    asked[1].answer();
    await settle();
    assert.equal(asker.shown.question.request, 'new');
    asked[0].answer();
    await settle();
    assert.equal(asker.shown.question.request, 'new');
    assert.equal(asker.history.length, 1);
});

test('an answer that comes while a newer question is out is shown, over its own question', async () => {
    const { asker, asked, settle, pass } = start();
    asker.ask(ask('old'));
    pass(400);
    assert.ok(asker.isLate());
    asker.ask(ask('new'));
    asked[0].answer();
    await settle();
    assert.equal(asker.shown.question.request, 'old');
    assert.equal(asker.waiting.question.request, 'new');
    pass(400);
    assert.ok(asker.isLate(), 'the newer one has waited as long as before');
    asked[1].answer();
    await settle();
    assert.equal(asker.shown.question.request, 'new');
    assert.equal(asker.waiting, null);
});

test('each question waits from when it was asked itself', async () => {
    const { asker, asked, settle, pass } = start();
    assert.ok(!asker.isLate());
    asker.ask(ask('first'));
    pass(250);
    asked[0].answer();
    await settle();
    pass(1);
    asker.ask(ask('second'));
    pass(300);
    assert.ok(!asker.isLate());
    pass(1);
    assert.ok(asker.isLate());
});

test('while it keeps asking, slow answers are all shown, and nothing comes between them', async () => {
    for (const slow of [{}, { status: 504, body: sample.noAnswer }]) {
        const { asker, asked, settle, fire, pass } = start();
        asker.keep(() => ask('x'));
        pass(301);
        assert.ok(asker.isLate(), 'there is nothing to show yet');
        for (let i = 0; i < 5; i++) {
            pass(1500);
            asked[i].answer({ status: 200, body: sample.answer, ...slow, wholeNanos: 1.8e9 });
            await settle();
            assert.equal(asker.shown.number, i + 1);
            assert.deepEqual(fire(), [0]);
            pass(1500);
            assert.equal(asker.waiting.question.request, 'x');
            assert.equal(headline(asker, 'x', asker.isLate()).title, asker.shown.outcome.title);
            assert.ok(!headline(asker, 'x', asker.isLate()).earlier);
        }
    }
});

test('while nobody looks it does not ask again, and then it goes on with one question at a time', async () => {
    const { asker, asked, settle, fire } = start();
    asker.keep(() => ask('x'));
    asker.pause(true);
    asked[0].answer();
    await settle();
    assert.equal(asker.shown.number, 1, 'what was out is still shown');
    assert.deepEqual(fire(), []);
    asker.pause(false);
    assert.equal(asked.length, 2, 'at once');
    asker.pause(true);
    asker.pause(false);
    assert.equal(asked.length, 2, 'one is still out');
    asked[1].answer();
    await settle();
    asker.pause(true);
    assert.deepEqual(fire(), [], 'also when the next one was due');
    asker.stop();
    asker.pause(false);
    assert.equal(asked.length, 2, 'stopped is stopped');
});

test('keep asking has one question out at a time, with the form as it is then, until it is stopped', async () => {
    const { asker, asked, settle, fire } = start();
    let next = ask('first');
    asker.keep(() => next);
    assert.equal(asked.length, 1);
    assert.deepEqual(fire(), [], 'nothing before the answer');
    asked[0].answer();
    await settle();
    next = ask('changed');
    assert.deepEqual(fire(), [247], 'four a second, with the time it took');
    assert.equal(asked[1].request, 'changed');
    asked[1].answer();
    await settle();
    next = null;
    fire();
    assert.equal(asked.length, 2, 'a form with a mistake asks nothing');
    next = ask('mended');
    fire();
    assert.equal(asked[2].request, 'mended');
    asker.stop();
    asked[2].answer();
    await settle();
    assert.equal(asker.shown.question.request, 'mended');
    assert.deepEqual(fire(), []);
});

test('it goes on when nobody answers, but slower', async () => {
    const { asker, asked, settle, fire } = start();
    asker.keep(() => ask('x'));
    asked[0].answer({ failed: 'unreachable', wholeNanos: 1e6 });
    await settle();
    assert.equal(asker.shown.outcome.kind, 'DOWN');
    assert.deepEqual(fire(), [999]);
    asked[1].answer();
    await settle();
    assert.deepEqual(summary(asker.history), {
        asked: 2, unanswered: 1, whole: { middle: 3e6, slowest: 3e6 }, aeron: { middle: 151_000, slowest: 151_000 },
    });
    assert.equal(summary([]), null);
    assert.equal(summary([{ wholeNanos: 1, aeronNanos: null }]).whole, null);
});

test('asking by hand while it keeps asking does not start a second round', async () => {
    const { asker, asked, settle, fire } = start();
    asker.keep(() => ask('kept'));
    asked[0].answer();
    await settle();
    asker.ask(ask('by hand'));
    assert.deepEqual(fire(), []);
    asked[1].answer();
    await settle();
    assert.equal(fire().length, 1);
});

test('the post measures from before it is sent until the last byte, and never throws', async () => {
    let clock = 100;
    const reply = (text, status = 200) => async () => ({ status, text: async () => { clock += 5; return text; } });
    const good = await postTo('/quotes', () => clock, reply('{"a":1}'))({});
    assert.deepEqual(good, { status: 200, body: { a: 1 }, wholeNanos: 5e6 });
    assert.equal((await postTo('/quotes', () => clock, reply('<html>', 404))({})).body, null);
    const broken = (error) => postTo('/quotes', () => clock, async () => { throw error; })({});
    assert.equal((await broken(new TypeError('Failed to fetch'))).failed, 'unreachable');
    assert.equal((await broken(new DOMException('', 'TimeoutError'))).failed, 'timeout');
});

test('the line is broken by a pause and by a question that nobody answered', () => {
    const history = [[0, 1], [250, 2], [500, null], [10_000, 4]].map(([time, aeronNanos]) => ({ time, aeronNanos, wholeNanos: 9 }));
    assert.deepEqual(points(history, 'aeronNanos'), [[0, 1], [250, 2], [500, null], [501, null], [10_000, 4]]);
});

// --- Links between the pages

test('on the usual ports a link is just a link', () => {
    const here = new URL('http://localhost:8083/rfq/#2');
    assert.equal(addressOf('control', '/control/', 'rfq', here), 'http://localhost:8081/control/');
    assert.equal(addressOf('dashboard', '/', 'rfq', here), 'http://localhost:8082/');
});

test('what a page was told goes along with every link, and nobody is told what they know', () => {
    const here = new URL('http://localhost:9083/rfq/?control=9081');
    const control = addressOf('control', '/control/clients/', 'rfq', here);
    assert.equal(control, 'http://localhost:9081/control/clients/?rfq=9083');
    const dashboard = addressOf('dashboard', '/', 'control', new URL(control));
    assert.equal(dashboard, 'http://localhost:8082/?control=9081&rfq=9083');
    assert.equal(addressOf('rfq', '/rfq/', 'dashboard', new URL(dashboard)), 'http://localhost:9083/rfq/?control=9081');
    assert.equal(addressOf('control', '/control/', 'control', new URL(control)), 'http://localhost:9081/control/?rfq=9083');
});

test('a port that is none is the usual one', () => {
    for (const wrong of ['', '0', '70000', 'x', '80.5', '8081@example.com', '//example.com']) {
        const here = new URL(`http://127.0.0.1:8083/rfq/?control=${encodeURIComponent(wrong)}`);
        assert.equal(addressOf('control', '/control/', 'rfq', here), 'http://127.0.0.1:8081/control/', wrong);
    }
});

// --- Whose answer it is

const FORM = { client: { id: 2, name: 'Gold client 2' }, about: 'base:EUR', side: 'SELL', amount: '10M', spread: '', count: '3' };
const asking = (form) => {
    const { request } = read({ ...FORM, ...form });
    return { request, text: question(request, 'Gold client 2') };
};
const SELLS = 'Earlier question: Gold client 2 sells 10M EUR, against anything. ';

test('an answer to anything else than what the form says is marked, until the new one is asked and answered', async () => {
    const { asker, asked, settle } = start();
    asker.ask(asking());
    asked[0].answer();
    await settle();
    const head = (form) => headline(asker, read({ ...FORM, ...form }).request, asker.isLate());
    const others = [{ client: { id: 3 } }, { client: null }, { about: 'pair:EURUSD' }, { about: 'base:GBP' }, { about: 'any' }, { side: 'BUY' },
        { side: 'TWO_WAY' }, { amount: '11M' }, { amount: '' }, { spread: '2' }, { spread: 'x' }, { count: '4' }];
    for (const other of others) {
        const { earlier, title, asked: small, answer } = head(other);
        assert.ok(earlier, JSON.stringify(other));
        assert.equal(title, `${SELLS}Press Ask for the new one`);
        assert.equal(small, asker.shown.outcome.title);
        assert.equal(answer, sample.answer);
    }
    for (const same of [{}, { amount: '10,000,000' }, { spread: ' ' }]) {
        assert.ok(!head(same).earlier, JSON.stringify(same));
        assert.equal(head(same).title, asker.shown.outcome.title);
    }
    asker.ask(asking({ side: 'BUY' }));
    assert.equal(head({ side: 'BUY' }).title, `${SELLS}Waiting for the new one`);
    assert.ok(head({}).earlier, 'the newest one asked counts, also if the form was set back');
    asked[1].answer();
    await settle();
    assert.ok(!head({ side: 'BUY' }).earlier);
    assert.match(head({ side: 'BUY' }).asked, / buys /);
});

test('a seller is answered while the buyer is still out: it says whose answer it is, once, until the buyer has one', async () => {
    const { asker, asked, settle, pass } = start();
    const titles = [];
    const look = () => {
        const { title } = headline(asker, asking({ side: 'BUY' }).request, asker.isLate());
        if (titles.at(-1) !== title) {
            titles.push(title);
        }
    };
    asker.ask(asking());
    pass(400);
    asker.ask(asking({ side: 'BUY' }));
    pass(400);
    look();
    asked[0].answer();
    await settle();
    for (let i = 0; i < 20; i++) {
        look();
        pass(100);
    }
    asked[1].answer({ failed: 'timeout', status: undefined, body: undefined });
    await settle();
    look();
    assert.deepEqual(titles, ['Waiting for an answer', `${SELLS}Waiting for the new one`, asker.shown.outcome.title]);
});

test('while it keeps asking, another question in the form is said once, also while answers to the earlier one come in', async () => {
    const { asker, asked, settle, fire, pass } = start();
    let form = {};
    const titles = [];
    const look = () => {
        const { title } = headline(asker, asking(form).request, asker.isLate());
        if (titles.at(-1) !== title) {
            titles.push(title);
        }
    };
    asker.keep(() => asking(form));
    asker.changed = look;
    for (let i = 0; i < 6; i++) {
        pass(1500);
        look();
        if (i === 3) {
            form = { side: 'BUY' };
            look();
        }
        asked[i].answer();
        await settle();
        fire();
    }
    const answered = asker.shown.outcome.title;
    assert.deepEqual(titles, ['Waiting for an answer', answered, `${SELLS}Waiting for the new one`, answered]);
    assert.match(asker.shown.question.text, / buys /);
});

test('asking the same again by hand leaves the answer, and says so in the small line only', async () => {
    const { asker, asked, settle, pass } = start();
    asker.ask(asking());
    asked[0].answer();
    await settle();
    asker.ask(asking());
    const head = () => headline(asker, asking().request, asker.isLate());
    const before = head();
    assert.equal(before.asked, 'Gold client 2 sells 10M EUR, against anything');
    pass(301);
    assert.deepEqual(head(), { ...before, asked: `${before.asked}. Asked again, waiting` });
});

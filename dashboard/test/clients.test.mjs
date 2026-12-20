// The clients' page without its DOM: what an edit comes to, conflicts, pulls, and what is in use where.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { Sender } from '../public/control/sender.js';
import { Book } from '../public/control/clients/book.js';
import { Reader } from '../public/control/clients/reader.js';
import { FIELDS, GENERAL, RATE, applied, differences, problemsIn, switched, valueAt, withGeneral, withValueAt }
    from '../public/control/clients/overlay.js';
import { unusual } from '../public/control/clients/unusual.js';
import { clientWords, nameOf } from '../public/control/clients/words.js';

const sample = JSON.parse(readFileSync(new URL('../sample-clients.json', import.meta.url)));
const [MARKUP, SKEW, SPREAD, AMOUNT] = FIELDS;
const NEWEST = sample.events.revision;
const copy = (value) => structuredClone(value);

/** A book with the sample's clients, all of them in use by one instance. */
function start() {
    const clock = { millis: 1_000_000 };
    const book = new Book(() => clock.millis);
    const server = copy(sample.found);
    let time = 0;
    /** One message: what each instance has, as `{ revision, ageMillis }`. */
    const hear = (...instances) => book.hear({
        ...sample.events, time: ++time,
        instances: instances.map((each, i) => ({ ...sample.events.instances[0], instance: i + 1, ...each })),
    });
    /** Someone else, or we, set something at the service. */
    const set = (id, revision, change) => Object.assign(server.clients.find((each) => each.id === id), change, { revision });
    const read = () => book.ingest(copy(server), true);
    read();
    hear({ revision: NEWEST });
    return { book, clock, server, hear, set, read };
}

function service({ book, clock, server }, ...answers) {
    const asked = [];
    const post = async (body) => {
        asked.push(body.changes);
        const answer = answers.length > 1 ? answers.shift() : answers[0];
        const { status, body: said } = typeof answer === 'function' ? answer(body.changes) : answer;
        if (status === null) {
            throw new Error('no answer');
        }
        return { status, body: said };
    };
    const sleep = async (millis) => { clock.millis += millis; };
    return { asked, sender: new Sender(book, post, async () => copy(server), { now: () => clock.millis, sleep }) };
}
const ok = (revision) => ({ status: 200, body: { revision } });
const lost = { status: null };

// --- What an edit comes to

test('a change for one pair starts from the setting for all pairs, and then stands by itself', () => {
    const { book } = start();
    const gold = book.client(2);
    book.type(gold, 'USDJPY', SKEW, '-0.4');
    assert.deepEqual(gold.wanted.pairs.USDJPY, { ...gold.config.general, skewTicks: -4 });
    book.type(gold, GENERAL, MARKUP, '0.9');
    assert.equal(valueAt(gold.wanted, 'USDJPY', MARKUP), 3);
    assert.equal(valueAt(gold.wanted, 'EURUSD', MARKUP), -1);
    assert.equal(valueAt(gold.wanted, 'GBPUSD', MARKUP), 9);
    assert.deepEqual(sample.found.clients[1].pairs, gold.config.pairs, 'what is set does not change');
});

test('typing a value and taking it back leaves nothing staged, and no copy for the pair', () => {
    const { book } = start();
    const gold = book.client(2);
    book.type(gold, 'USDJPY', MARKUP, '0.5');
    book.type(gold, 'USDJPY', MARKUP, '.30');
    assert.equal(gold.staged, null);
    // EURUSD has a setting of its own already. It keeps it, though it may now say the same.
    for (const { key } of FIELDS) {
        book.stage(gold, 'EURUSD', FIELDS.find((each) => each.key === key), gold.config.general[key]);
    }
    assert.ok(gold.wanted.pairs.EURUSD);
});

test('a pair that goes back to the setting for all pairs stays on or off', () => {
    const { config } = start().book.client(2);
    assert.deepEqual(withGeneral(config, 'EURUSD').pairs, {});
    const off = switched(config, 'EURUSD', false);
    assert.deepEqual(withGeneral(off, 'EURUSD').pairs.EURUSD, { ...config.general, enabled: false });
});

test('steps from one version to another can be made again from a third', () => {
    const { config } = start().book.client(2);
    let mine = withValueAt(config, GENERAL, RATE, 50);
    mine = withValueAt(mine, 'USDJPY', SPREAD, 8);
    mine = withGeneral(mine, 'EURUSD');
    const steps = differences(config, mine);
    assert.deepEqual(steps.map(({ scope, kind }) => [scope, kind]), [[GENERAL, 'value'], ['EURUSD', 'general'], ['USDJPY', 'own']]);
    assert.deepEqual(applied(steps, config), mine);
    // Someone pulled the client meanwhile. The edits do not switch it on again.
    const pulled = applied(steps, switched(config, GENERAL, false));
    assert.ok([pulled.general, ...Object.values(pulled.pairs)].every(({ enabled }) => !enabled));
    assert.equal(pulled.pairs.USDJPY.minSpreadTicks, 8);
});

test('out of limits, or no number, stops a send, and says where', () => {
    const { book } = start();
    const gold = book.client(2);
    book.type(gold, 'EURUSD', SKEW, '10.1');
    assert.deepEqual(problemsIn(gold.wanted, book.limits).map(({ scope, field }) => [scope, field]), [['EURUSD', SKEW]]);
    assert.equal(book.whyNotSend(), 'Not valid');
    book.type(gold, 'EURUSD', SKEW, '10.0');
    assert.equal(book.whyNotSend(), null);
    book.type(gold, GENERAL, RATE, '1.5');
    assert.equal(book.whyNotSend(), 'Not valid');
    assert.match(clientWords.problem(book.problems()[0]), /^Gold client 2 requests a second: /);
    book.type(gold, GENERAL, RATE, '0');
    assert.equal(book.whyNotSend(), 'Not valid');
    book.type(gold, GENERAL, RATE, '10000');
    book.type(gold, GENERAL, AMOUNT, '0.5');
    assert.equal(gold.wanted.general.maxAmount, 500_000);
    assert.equal(book.whyNotSend(), null);
});

test('the same edit on two clients is one line, which takes back both', () => {
    const { book } = start();
    [1, 3].forEach((id) => book.type(book.client(id), GENERAL, SKEW, '0.2'));
    book.type(book.client(1), 'EURUSD', MARKUP, '0.1');
    const [line, own] = book.summary();
    assert.equal(nameOf(line.cells), 'Platinum client 1, Silver client 3');
    assert.match(clientWords.line(own).what, /EURUSD gets its own setting/);
    book.drop(line);
    assert.deepEqual(book.stagedCells().map(({ id }) => id), [1]);
    assert.equal(valueAt(book.client(1).wanted, GENERAL, SKEW), 0);
    // Its own setting was made when the skew was staged, and stays as the line says.
    assert.equal(valueAt(book.client(1).wanted, 'EURUSD', MARKUP), 1);
});

// --- Sending

test('a send carries whole clients in the form of the contract, and is pending until every instance has it', async () => {
    const all = start();
    const { book, hear, clock } = all;
    const { sender, asked } = service(all, ok(NEWEST + 11));
    book.type(book.client(2), GENERAL, MARKUP, '0.4');
    await sender.send();
    const { changes: [expected] } = sample.changes.request;
    assert.deepEqual(asked, [[expected]]);
    assert.equal(book.client(2).staged, null);
    assert.equal(book.stateOf(book.client(2)).id, 'pending');
    assert.equal(book.stateOf(book.client(1)).id, 'live', 'the others are not held up');

    clock.millis += 700;
    hear({ revision: NEWEST + 11 }, { revision: NEWEST });
    assert.equal(book.stateOf(book.client(2)).id, 'pending');
    hear({ revision: NEWEST + 11 }, { revision: null });
    assert.equal(book.stateOf(book.client(2)).id, 'pending');
    hear({ revision: NEWEST + 11 }, { revision: NEWEST + 11 });
    assert.equal(book.stateOf(book.client(2)).id, 'live');
    assert.deepEqual([book.log[0].state, book.log[0].tookMillis], ['live', 700]);
});

test('an instance that is gone holds nothing up, and nothing is in use without one', () => {
    const { book, hear } = start();
    hear({ revision: NEWEST }, { revision: NEWEST - 100, ageMillis: 60_000 });
    assert.equal(book.stateOf(book.client(2)).id, 'live');
    assert.match(book.stateOfInstance(book.live.instances[1]).text, /Not heard for 60 s/);
    hear({ revision: NEWEST, ageMillis: 60_000 });
    assert.equal(book.stateOf(book.client(2)).id, 'pending');
    hear();
    assert.equal(book.stateOf(book.client(2)).id, 'pending');
    assert.equal(book.stateOf(book.client(2), GENERAL, false).id, 'stale');
});

test('what the page says of an instance', () => {
    const { book } = start();
    book.hear(sample.events);
    assert.deepEqual(sample.events.instances.map((each) => book.stateOfInstance(each).text),
        ['Has everything', 'Getting the list: 1260 of 5000 clients']);
    assert.equal(book.hear(sample.events), false);
});

test('an edit by someone else is a conflict, and on or off is not', () => {
    const { book, set, read } = start();
    const gold = book.client(2);
    book.type(gold, GENERAL, SKEW, '0.5');
    set(2, NEWEST + 1, { general: { ...gold.config.general, enabled: false } });
    read();
    assert.equal(gold.conflicted, false);
    assert.deepEqual([gold.wanted.general.enabled, gold.wanted.general.skewTicks], [false, 5]);

    set(2, NEWEST + 2, { general: { ...gold.config.general, markupTicks: 7 } });
    read();
    assert.equal(gold.conflicted, true);
    assert.equal(book.whyNotSend(), 'Conflict');
    assert.deepEqual(clientWords.conflict(gold), { theirs: ['markup +0.3 → +0.7 pips'], yours: ['skew 0.0 → +0.5 pips'] });
    gold.rebase();
    assert.equal(book.whyNotSend(), null);
    assert.deepEqual([gold.wanted.general.markupTicks, gold.wanted.general.skewTicks], [7, 5]);
});

test('a send that was too late is not taken, and shows what they did', async () => {
    const all = start();
    const { book, set } = all;
    const { sender } = service(all, () => {
        set(2, NEWEST + 5, { maxRequestsPerSecond: 20 });
        return { status: 409, body: { conflicts: [{ id: 2, revision: NEWEST + 5 }] } };
    });
    book.type(book.client(2), GENERAL, SKEW, '0.5');
    await sender.send();
    assert.match(book.log[0].text, /A client was changed by someone else first/);
    assert.equal(book.client(2).conflicted, true);
    assert.equal(book.client(2).config.maxRequestsPerSecond, 20);
});

test('a refusal is shown at the field, and the edits stay', async () => {
    const all = start();
    const { sender } = service(all, { status: 400, body: sample.changes.refused });
    const gold = all.book.client(2);
    all.book.type(gold, 'EURUSD', SKEW, '0.5');
    await sender.send();
    assert.match(all.book.log[0].text, /Refused \(400\)\. Gold client 2 EURUSD skewTicks Skew must be/);
    assert.equal(gold.refused[0].pair, 'EURUSD');
    assert.ok(gold.staged);
});

// --- Pull and resume

test('a pull of the client switches off every setting it has, and leaves the edits staged', async () => {
    const all = start();
    const { book, hear } = all;
    const { sender, asked } = service(all, ok(NEWEST + 11));
    const gold = book.client(2);
    book.type(gold, GENERAL, MARKUP, '0.6');
    await sender.pull([gold.target()]);
    const [[{ client }]] = asked;
    assert.deepEqual([client.general.enabled, client.pairs.EURUSD.enabled, client.general.markupTicks], [false, false, 3]);
    assert.equal(gold.wanted.general.markupTicks, 6);
    assert.equal(gold.conflicted, false);
    assert.equal(book.stateOf(gold).text, 'Pulling');
    hear({ revision: NEWEST + 11 });
    assert.deepEqual([book.stateOf(gold).id, gold.target().pulling], ['off', null]);
});

test('a pull of one pair leaves the others, and resume leaves no copy behind', async () => {
    const all = start();
    const { book, hear } = all;
    const { sender, asked } = service(all, ok(NEWEST + 11), ok(NEWEST + 12));
    const gold = book.client(2);
    await sender.pull([gold.target('USDJPY')]);
    hear({ revision: NEWEST + 11 });
    assert.equal(book.stateOf(gold, 'USDJPY').id, 'off');
    assert.equal(book.stateOf(gold, 'EURUSD').id, 'live');
    assert.equal(book.stateOf(gold).text, '1 off');
    assert.deepEqual(book.offForAnotherReason(gold), ['USDJPY']);
    await sender.resume([{ cell: gold.target('USDJPY'), config: gold.config }]);
    assert.deepEqual(Object.keys(asked[1][0].client.pairs), ['EURUSD']);
});

test('resuming a client asks first about pairs that were pulled before it', async () => {
    const all = start();
    const { book } = all;
    const { sender } = service(all, ok(NEWEST + 11), ok(NEWEST + 12));
    const gold = book.client(2);
    await sender.pull([gold.target('USDJPY')]);
    await sender.pull([gold.target()]);
    // EURUSD has its own setting too, and went off with the client.
    assert.deepEqual(book.offForAnotherReason(gold), ['USDJPY']);
});

test('a pull tries again on top of what someone changed, and after a lost answer', async () => {
    const all = start();
    const { book, set } = all;
    const { sender, asked } = service(all, () => {
        set(2, NEWEST + 5, { maxRequestsPerSecond: 20 });
        return { status: 409, body: { conflicts: [{ id: 2, revision: NEWEST + 5 }] } };
    }, lost, ok(NEWEST + 11));
    await sender.pull([book.client(2).target()]);
    assert.deepEqual(asked.map(([{ basedOnRevision, client }]) => [basedOnRevision, client.maxRequestsPerSecond]),
        [[sample.found.clients[1].revision, 500], [NEWEST + 5, 20], [NEWEST + 5, 20]]);
    assert.equal(book.log[0].state, 'pending');
});

test('a pull whose answer was lost is found to be in place', async () => {
    const all = start();
    const { sender, asked } = service(all, ([{ client }]) => {
        all.set(2, NEWEST + 11, client);
        return lost;
    });
    await sender.pull([all.book.client(2).target()]);
    assert.equal(asked.length, 1);
    assert.equal(all.book.log[0].state, 'pending');
    all.hear({ revision: NEWEST + 11 });
    assert.equal(all.book.log[0].state, 'live');
});

for (const scope of [GENERAL, 'EURUSD']) {
    test(`a client that looks off is pulled too, and is off when the service says so: ${scope}`, async () => {
        const all = start();
        const { book, set, hear, read } = all;
        // Bronze client 4 is off here. Someone has just resumed it, and we have not read that yet.
        const bronze = book.client(4);
        const was = bronze.config.revision;
        assert.equal(book.stateOf(bronze, scope).text, 'Off');
        const on = { general: { ...bronze.config.general, enabled: true } };
        let meanwhile;
        const { sender, asked } = service(all, () => {
            meanwhile = book.stateOf(bronze, scope).text;
            return { status: 409, body: { conflicts: [{ id: 4, revision: NEWEST + 5 }] } };
        }, () => {
            set(4, NEWEST + 5, on);
            return { status: 409, body: { conflicts: [{ id: 4, revision: NEWEST + 5 }] } };
        }, ok(NEWEST + 11));
        await sender.pull([bronze.target(scope)]);
        assert.equal(meanwhile, 'Pulling');
        // The first read was from before they resumed it, and did not count as off.
        assert.deepEqual(asked.map(([{ basedOnRevision }]) => basedOnRevision), [was, was, NEWEST + 5]);
        const [{ client }] = asked.at(-1);
        assert.equal((client.pairs[scope] ?? client.general).enabled, false);
        assert.equal(book.stateOf(bronze, scope).text, 'Pulling');
        set(4, NEWEST + 11, client);
        read();
        hear({ revision: NEWEST + 11 });
        assert.equal(book.stateOf(bronze, scope).text, 'Off');
    });
}

test('an old off does not end the alarm of a pull that failed', async () => {
    const all = start();
    const { book, set, hear, read } = all;
    const bronze = book.client(4);
    const { sender } = service(all, { status: 400, body: {} });
    await sender.pull([bronze.target()]);
    hear({ revision: NEWEST });
    read();
    assert.deepEqual(book.latePulls(), [bronze.target()]);
    set(4, NEWEST + 5, {});
    read();
    hear({ revision: NEWEST + 5 });
    assert.deepEqual(book.latePulls(), []);
});

test('a pull that failed or takes long is an alarm until an instance confirms that it is off', async () => {
    const all = start();
    const { book, clock, hear } = all;
    const { sender } = service(all, lost);
    const gold = book.client(2);
    await sender.pull([gold.target()]);
    assert.equal(book.log[0].state, 'failed');
    assert.deepEqual(book.latePulls(), [gold.target()]);

    const { sender: again } = service(all, ok(NEWEST + 11));
    await again.pull(book.latePulls());
    clock.millis += 5000;
    hear({ revision: NEWEST });
    assert.equal(book.latePulls().length, 1);
    hear({ revision: NEWEST + 11 });
    assert.equal(book.latePulls().length, 0);
});

test('clients out of sight are kept while something is open, and then forgotten', async () => {
    const all = start();
    const { book } = all;
    book.selected = book.client(1);
    book.type(book.client(3), GENERAL, SKEW, '0.2');
    const none = { ...copy(sample.found), clients: [], matched: 0 };
    book.ingest(none, true);
    assert.deepEqual(book.others().map(({ id }) => id), [1, 3]);
    assert.equal(book.client(2), undefined);
    book.discard();
    book.ingest(none, true);
    assert.equal(book.client(3), undefined);
});

test('an answer from before our change does not bring the old setting back', async () => {
    const all = start();
    const { book, read, clock } = all;
    const { sender } = service(all, ok(NEWEST + 11));
    book.type(book.client(2), GENERAL, MARKUP, '0.4');
    await sender.send();
    read();
    assert.equal(book.client(2).config.general.markupTicks, 4);
    // A service that was set back is believed in the end.
    clock.millis += 6000;
    read();
    assert.equal(book.client(2).config.general.markupTicks, 3);
});

test('an answer that was overtaken by a newer one is ignored', () => {
    const { book, server, set, read, hear } = start();
    const old = copy(server);
    set(2, NEWEST + 5, { maxRequestsPerSecond: 20 });
    hear({ revision: NEWEST + 5 });
    book.live.revision = NEWEST + 5;
    read();
    book.ingest(old);
    assert.equal(book.client(2).config.maxRequestsPerSecond, 20);
});

// --- Reading

/** A service whose answers can be held back or fail. */
function reading({ book, server }) {
    const asked = [];
    const service = { down: false };
    const reader = new Reader(book, async (query) => {
        asked.push(query);
        if (service.down) {
            throw new Error('down');
        }
        const clients = server.clients.filter(({ id }) => !query.ids || query.ids.split(',').includes(String(id)));
        return copy({ ...server, clients });
    });
    return { reader, asked, service };
}

test('a read that failed is made good by the next event, though nothing has changed', async () => {
    const { reader, asked, service } = reading(start());
    await reader.refresh(NEWEST);
    for (const fail of [() => reader.search('gold'), () => reader.select(999)]) {
        service.down = true;
        await fail();
        assert.equal(reader.unreachable, true);
        await reader.refresh(NEWEST);
        assert.equal(reader.unreachable, true);
        service.down = false;
        await reader.refresh(NEWEST);
        assert.equal(reader.unreachable, false);
        assert.deepEqual(asked.at(-1), { find: 'gold' }, 'what is in the search field now');
    }
    const before = asked.length;
    await reader.refresh(NEWEST);
    assert.equal(asked.length, before, 'nothing new, so nothing is read');
    await reader.refresh(NEWEST + 1);
    assert.equal(asked.length, before + 1);
});

test('the first client is the one in the address, or else the first found', async () => {
    const all = start();
    const { reader } = reading(all);
    await reader.search('', 3);
    assert.equal(all.book.selected.id, 3);
    await reader.select(Number.NaN);
    assert.equal(all.book.selected.id, 1);
});

// --- A second look

test('discounts, large changes and many clients are asked about, and small ones are not', () => {
    const { book } = start();
    const [platinum, gold] = [book.client(1), book.client(2)];
    book.type(gold, GENERAL, MARKUP, '0.4');
    assert.deepEqual(unusual(book), []);
    book.type(gold, GENERAL, MARKUP, '-0.2');
    assert.match(unusual(book)[0].text, /discount of 0.2 pips .* on 1 pair$/);
    book.type(platinum, 'EURUSD', MARKUP, '-0.3');
    assert.ok(unusual(book).some(({ text, cells }) => /for EURUSD$/.test(text) && cells[0] === platinum));
    book.discard();
    book.type(gold, GENERAL, RATE, '5000');
    assert.match(unusual(book)[0].text, /requests a second from 500 to 5000/);
    // As many as it takes, with an edit too small to ask about.
    book.discard();
    const [like] = sample.found.clients;
    const found = { ...sample.found, clients: Array.from({ length: 11 }, (_, i) => ({ ...like, id: i + 1 })) };
    book.ingest(copy(found), true);
    book.shown.forEach((client) => book.type(client, GENERAL, SKEW, '0.1'));
    assert.deepEqual(unusual(book).map(({ text }) => text), ['Changes 11 clients at once']);
});

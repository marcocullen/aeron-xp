// The stand-in for the gateway has to answer as docs/RFQ.md says, or the page is built against a fiction.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { request } from 'node:http';
import { after, before, test } from 'node:test';
import { MockRfq } from '../mock-rfq.mjs';
import { outcomeOf } from '../public/rfq/answer.js';

const sample = JSON.parse(readFileSync(new URL('../sample-rfq.json', import.meta.url)));
const mock = new MockRfq();
let port;
before(async () => { port = await mock.listen(0); });
after(() => mock.close());

/** Not `fetch`, which does not let us set the host or the origin. */
function ask(method, path, body = '', headers = { 'Content-Type': 'application/json' }) {
    return new Promise((resolve, reject) => {
        const asking = request({ host: 'localhost', port, method, path, headers }, async (response) => {
            let text = '';
            for await (const chunk of response) {
                text += chunk;
            }
            resolve({ status: response.statusCode, body: text.startsWith('{') ? JSON.parse(text) : text });
        });
        asking.on('error', reject);
        asking.end(typeof body === 'string' ? body : JSON.stringify(body));
    });
}
const quote = (values = {}) => ask('POST', '/quotes', { ...sample.request, ...values });

/** The names, in their order, and the types. */
const shape = (value) => (Array.isArray(value) ? value.slice(0, 1).map(shape)
    : value === null || typeof value !== 'object' ? typeof value
        : Object.entries(value).map(([key, each]) => [key, shape(each)]));

async function withFault(fault, act) {
    mock.faults.add(fault);
    try {
        return await act();
    } finally {
        mock.faults.delete(fault);
    }
}

test('the messages have the shape of the sample', async () => {
    const { status, body } = await quote();
    assert.equal(status, 200);
    assert.deepEqual(shape(body), shape(sample.answer));
    assert.deepEqual(shape((await ask('GET', '/clients?find=')).body), shape(sample.clients));
    assert.deepEqual(shape((await withFault('no-instance', quote)).body), shape(sample.noAnswer));
});

test('the parts fit into each other', async () => {
    const { body } = await quote({ maxResults: 10 });
    assert.ok(body.gatewayNanos > body.roundTripNanos && body.roundTripNanos > body.serviceNanos);
    assert.ok(body.matches.length > 1);
    let cost = 0;
    for (const { ageNanos, journey, costMilliBps, amount, bid, ask: offer } of body.matches) {
        assert.equal(ageNanos, journey.shelfNanos + journey.answeringNanos + journey.flightNanos);
        assert.ok(costMilliBps >= cost && amount >= sample.request.amount && bid < offer);
        cost = costMilliBps;
    }
});

test('it looks at what is asked', async () => {
    assert.deepEqual((await quote({ amount: 26_000_000 })).body.reason, 'AMOUNT');
    assert.deepEqual((await quote({ maxSpreadMilliBps: 1 })).body.reason, 'SPREAD');
    assert.equal((await quote({ clientId: 6000 })).body.status, 'UNKNOWN_CLIENT');
    assert.equal((await quote({ pair: 'EURUSD', baseCurrency: null })).body.matches.length, 1);
    for (const [field, value] of [['amount', 1.5], ['amount', '1'], ['pair', 'EURUSD'], ['side', 'sell'], ['maxResults', 11], ['tier', 1]]) {
        assert.equal((await quote({ [field]: value })).status, 400, field);
    }
    assert.equal((await ask('POST', '/quotes', '{')).status, 400);
    assert.equal((await ask('POST', '/quotes', ' '.repeat(5000))).status, 413);
    assert.equal((await ask('POST', '/quotes', sample.request, { 'Content-Type': 'text/plain' })).status, 415);
    assert.equal((await ask('GET', '/quotes')).status, 405);
    assert.equal((await ask('GET', '/clients', '', { Origin: 'http://example.com' })).status, 403);
    assert.equal((await ask('GET', '/clients', '', { Host: 'example.com' })).status, 403);
});

test('each fault is something that the page has words for', async () => {
    const kinds = { 'no-match': 'NO_MATCH', 'no-price': 'NO_PRICE', 'bad-request': 'BAD_REQUEST', 'unknown-client': 'UNKNOWN_CLIENT',
        'not-ready': 'NOT_READY', busy: 'BUSY', 'no-answer': 'NO_ANSWER', 'no-instance': 'NO_ANSWER', 'gateway-busy': 'GATEWAY_BUSY', refuse: 'REFUSED',
        clocks: 'QUOTED', second: 'QUOTED' };
    for (const [fault, kind] of Object.entries(kinds)) {
        const { status, body } = await withFault(fault, quote);
        assert.equal(outcomeOf({ status, body }).kind, kind, fault);
    }
    assert.equal((await withFault('clocks', quote)).body.matches[0].journey, null);
    await withFault('down', () => assert.rejects(quote()));
    assert.equal((await withFault('unheard', () => ask('GET', '/clients'))).body.total, 0);
});

test('faults are switched from a page, and the pages are served', async () => {
    assert.equal((await ask('GET', '/mock/slow')).status, 303);
    assert.ok(mock.faults.has('slow'));
    await ask('GET', '/mock/slow');
    assert.ok(!mock.faults.has('slow'));
    assert.match((await ask('GET', '/mock')).body, /no-answer/);
    assert.match((await ask('GET', '/rfq/')).body, /Ask for a quote/);
    assert.equal((await ask('GET', '/')).status, 302);
});

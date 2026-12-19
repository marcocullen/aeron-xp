// The stand-in for the control service has to answer as docs/CONTROL.md says, or the panel is built against a fiction.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { request } from 'node:http';
import { after, before, test } from 'node:test';
import { MockControl } from '../mock-control.mjs';

const mock = new MockControl();
let port;
before(async () => { port = await mock.listen(0); });
after(() => mock.close());

/** Not `fetch`, which does not let us set the host or the origin. */
function ask(method, path, body, headers = { 'Content-Type': 'application/json' }) {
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
const post = (...changes) => ask('POST', '/changes', { changes });

async function changeOf(pair, tier, values = {}) {
    const { body } = await ask('GET', '/snapshot');
    const { revision, ...config } = body.pairs.find(({ symbol }) => symbol === pair).tiers.find((each) => each.tier === tier).config;
    return { pair, tier, basedOnRevision: revision, config: { ...config, ...values } };
}

test('the message has the shape of the sample', async () => {
    const shape = (value) => (Array.isArray(value) ? value.length === 0 ? [] : [shape(value[0])]
        : value === null || typeof value !== 'object' ? typeof value
            : Object.fromEntries(Object.entries(value).map(([key, each]) => [key, shape(each)]).sort()));
    const sample = JSON.parse(readFileSync(new URL('../sample-desk.json', import.meta.url)));
    const { body } = await ask('GET', '/snapshot');
    assert.deepEqual(shape(body), shape(sample));
    assert.equal(body.pairs.length, 28);
});

test('a change is taken, and in time becomes live', async () => {
    const { status, body } = await post(await changeOf('EURUSD', 1, { skewTicks: 4 }));
    assert.equal(status, 200);
    const cell = () => mock.message().pairs[0].tiers[0];
    assert.equal(cell().config.revision, body.revision);
    assert.ok(cell().liveRevision < body.revision);
    const giveUpAt = Date.now() + 5000;
    while (cell().liveRevision < body.revision && Date.now() < giveUpAt) {
        await new Promise((resolve) => { setTimeout(resolve, 20); });
    }
    assert.equal(cell().liveRevision, body.revision);
});

test('one bad change refuses them all', async () => {
    const good = await changeOf('GBPUSD', 1, { skewTicks: 4 });
    const { status, body } = await post(good, await changeOf('GBPUSD', 3, { skewTicks: 101 }));
    assert.equal(status, 400);
    assert.deepEqual(body.problems.map(({ pair, tier, field }) => [pair, tier, field]), [['GBPUSD', 3, 'skewTicks']]);
    assert.equal((await changeOf('GBPUSD', 1)).config.skewTicks, 0);
    const { revision, skewTicks, ...missing } = good.config;
    assert.equal((await post({ ...good, config: missing })).body.problems[0].field, 'skewTicks');
    assert.equal((await post({ ...good, pair: 'XXXYYY' })).status, 400);
    assert.equal((await ask('POST', '/changes', 'not json')).body.problems[0].pair, null);
});

test('an outdated change is a conflict', async () => {
    const old = await changeOf('AUDUSD', 1, { skewTicks: 4 });
    const { body: { revision } } = await post(old);
    assert.deepEqual(await post(old), { status: 409, body: { conflicts: [{ pair: 'AUDUSD', tier: 1, revision }] } });
});

test('only its own pages may ask, with JSON of a reasonable size', async () => {
    const json = { 'Content-Type': 'application/json' };
    assert.equal((await ask('POST', '/changes', '{}', { ...json, Origin: 'http://elsewhere.example' })).status, 403);
    assert.equal((await ask('GET', '/snapshot', '', { Host: 'elsewhere.example' })).status, 403);
    assert.equal((await ask('POST', '/changes', '{}', { 'Content-Type': 'text/plain' })).status, 415);
    assert.equal((await ask('POST', '/changes', 'x'.repeat(1_100_000))).status, 413);
});

test('it serves the panel, and leads to it', async () => {
    assert.equal((await ask('GET', '/')).status, 302);
    assert.match((await ask('GET', '/control/')).body, /Price control/);
    assert.equal((await ask('GET', '/../sample-desk.json')).status, 404);
});

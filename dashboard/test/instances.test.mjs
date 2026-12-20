// node --test dashboard/test/instances.test.mjs
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { instanceProblems, instances, overview } from '../public/instances.js';
import { Model } from '../public/model.js';

const read = (name) => JSON.parse(readFileSync(new URL(`../${name}`, import.meta.url)));
const pipeline = read('sample-snapshot.json');
const rfq = read('sample-rfq-instance.json');
/** What an instance counts in a second, in the tests below. */
const SECOND = { requestsReceived: 10_000, answeredQuoted: 9000, answeredNoMatch: 1000, quotesReceived: 9800, quotesKept: 9800, serviceWorkingNanos: 50e6 };

/**
 * A message so many seconds later, with these instances in it, each as `{ up, ...counters }`: how many seconds it has run,
 * and what is different.
 */
function message(second, all = {}) {
    const next = structuredClone(pipeline);
    next.time += second * 1000;
    for (const process of next.processes) {
        process.counters.received += second * 20_000;
    }
    for (const [name, { up = second, silent = 100, lost = 0, ...changes }] of Object.entries(all)) {
        const { processes: [process], stages } = structuredClone(rfq);
        const counters = Object.fromEntries(Object.keys(process.counters).map((label) => [label, (SECOND[label] ?? 0) * up]));
        next.processes.push({ ...process, name, silentMillis: silent, lostRecords: lost, counters: { ...counters, ready: 1, sessionsOpened: 32, ...changes } });
        next.stages.push(...stages.map((stage) => ({ ...stage, process: name })));
    }
    return next;
}

/** Each entry is one second: the instances in its message. */
function modelOf(...seconds) {
    const model = new Model();
    seconds.forEach((all, second) => model.ingest(message(second, all)));
    return model;
}
const texts = (problems) => problems.map(({ text }) => text).join('\n');
const named = (rows) => Object.fromEntries(rows.map((row) => [row.label, row]));

test('with no instance it says so, and the pipeline has no problem', () => {
    const model = modelOf({}, {});
    assert.deepEqual(instances(model, 'lastSecond'), []);
    assert.equal(overview(model).level, 'warning');
    assert.match(overview(model).text, /No RFQ instance has been heard from/);
    assert.deepEqual(instanceProblems(model), []);
    assert.equal(model.flow().requests, null, 'not known, which is not zero');
});

test('one instance: requests, answers by status with their share, and nothing lost', () => {
    const model = modelOf({ 'rfq-1': {} }, { 'rfq-1': {} }, { 'rfq-1': {} });
    const [only] = instances(model, 'lastSecond');
    assert.deepEqual(only.state, ['good', 'Ready']);
    assert.equal(only.requests.now, 10_000);
    assert.equal(only.requests.total, 20_000);
    assert.equal(only.sessions, 32);
    const answers = named(only.answers);
    assert.equal(only.answers.length, 7, 'every status, also those at 0');
    assert.equal(answers.answeredQuoted.now, 9000);
    assert.equal(answers.answeredBusy.now, 0);
    assert.deepEqual(only.losses.map(({ label, total }) => [label, total]), [['answersDropped', 0], ['requestsUnreadable', 0], ['quotesMissed', 0]]);
    assert.match(overview(model).text, /One instance, and it can answer. If it goes, nobody does/);
    assert.deepEqual(instanceProblems(model), []);
    assert.equal(model.flow().requests, 10_000);
    assert.equal(model.problems(instanceProblems(model)).length, 0);
});

test('the stage times are those of the window asked for, each with its instance', () => {
    const model = modelOf({ 'rfq-1': {}, 'rfq-2': {} });
    model.stage('rfq-2|rfq.answer').lastSecond.p99 = 5;
    model.stage('rfq-2|rfq.shelf').lastSecond.count = 0;
    const [one, two] = instances(model, 'lastSecond');
    assert.deepEqual(one.stages.map(({ key }) => key), ['rfq.answer', 'rfq.hop', 'rfq.shelf']);
    assert.equal(one.stages[0].summary.p99, rfq.stages[2].lastSecond.p99);
    assert.equal(two.stages[0].summary.p99, 5);
    assert.equal(two.stages[2].summary, null, 'no samples, no times');
    assert.equal(instances(model, 'lastTenSeconds')[1].stages[0].summary.count, rfq.stages[2].lastTenSeconds.count);
});

test('how long its threads had work, and a warning near their limit', () => {
    const model = modelOf({ 'rfq-1': {} }, { 'rfq-1': { driverWorkingNanos: 860e6 } });
    const threads = named(instances(model, 'lastSecond')[0].threads);
    assert.equal(threads.serviceWorkingNanos.share, 0.05);
    assert.equal(threads.driverWorkingNanos.share, 0.86);
    assert.match(texts(instanceProblems(model)), /^rfq-1 is near its limit: media driver at work 86% of the time.$/);
});

test('two instances come in order, and their requests add up', () => {
    const model = modelOf({ 'rfq-2': {}, 'rfq-1': {} }, { 'rfq-2': {}, 'rfq-1': {} });
    assert.deepEqual(instances(model, 'lastSecond').map(({ name }) => name), ['rfq-1', 'rfq-2']);
    assert.deepEqual(overview(model), { level: 'good', text: '2 of 2 instances can answer' });
    assert.equal(model.flow().requests, 20_000);
});

test('a killed instance shows what it last said as the past, and the other one carries on', () => {
    const dead = (silent) => ({ up: 1, silent });
    const model = modelOf({ 'rfq-1': {}, 'rfq-2': {} }, { 'rfq-1': {}, 'rfq-2': {} }, { 'rfq-1': dead(1100), 'rfq-2': {} },
        { 'rfq-1': dead(2100), 'rfq-2': {} }, { 'rfq-1': dead(3100), 'rfq-2': {} });
    const [one, two] = instances(model, 'lastTenSeconds');
    assert.equal(one.live, false);
    assert.match(one.state[1], /Silent for 3 s/);
    assert.equal(one.requests.now, null);
    assert.equal(one.requests.total, 10_000, 'the last it said');
    assert.equal(one.sessions, null);
    assert.ok(one.stages.every(({ summary }) => summary === null), 'also not those of the last ten seconds, which are not over');
    assert.equal(two.requests.now, 10_000);
    assert.deepEqual(overview(model), { level: 'warning', text: '1 of 2 instances can answer. If it goes too, nobody answers' });
    assert.equal(model.flow().requests, 10_000);
    assert.match(texts(model.problems(instanceProblems(model))), /rfq-1 has been silent for 3 s/);
});

test('started again, its counters start anew: no negative rate, and not ready until it has every client', () => {
    const both = { 'rfq-1': {}, 'rfq-2': {} };
    const model = modelOf(both, both, { ...both, 'rfq-1': { up: 1, silent: 3000 } }, { ...both, 'rfq-1': { up: 0, ready: 0, sessionsOpened: 0 } });
    const [one] = instances(model, 'lastSecond');
    assert.equal(one.requests.now, null, 'one message is not a rate');
    assert.equal(one.state[0], 'warning');
    assert.match(one.state[1], /Not ready/);
    assert.match(texts(model.problems(instanceProblems(model))), /rfq-1 has not heard of every client yet[^]*rfq-1 restarted/);
    assert.equal(overview(model).level, 'warning');

    model.ingest(message(4, { ...both, 'rfq-1': { up: 1 } }));
    const [again] = instances(model, 'lastSecond');
    assert.equal(again.requests.now, 10_000);
    assert.equal(again.requests.total, 10_000);
    assert.deepEqual(again.state, ['good', 'Ready']);
    assert.equal(overview(model).level, 'good');
});

test('with every instance gone nobody answers, and that is the worst there is', () => {
    const gone = { 'rfq-1': { up: 1, silent: 5000 }, 'rfq-2': { up: 1, silent: 5000 } };
    const model = modelOf({ 'rfq-1': {}, 'rfq-2': {} }, gone);
    assert.deepEqual(overview(model), { level: 'critical', text: 'None of 2 instances can answer' });
    assert.match(texts(instanceProblems(model)), /No RFQ instance is left/);
    assert.equal(model.problems(instanceProblems(model))[0].level, 'critical');

    model.ingest(message(2, {}));
    assert.match(instances(model, 'lastSecond')[0].state[1], /No longer reported/);
    assert.equal(overview(model).level, 'critical');
});

test('losses and refusals are shown once there are any, and are a problem while they go on', () => {
    const bad = { answersDropped: 40, quotesMissed: 7, busyWaiting: 100, sessionsRefused: 1 };
    const model = modelOf({ 'rfq-1': {} }, { 'rfq-1': { ...bad, lost: 5 } });
    const losses = named(instances(model, 'lastSecond')[0].losses);
    assert.equal(losses.answersDropped.now, 40);
    assert.equal(losses.busyWaiting.total, 100);
    assert.equal(losses.sessionsRefused.total, 1);
    assert.equal(losses.lostRecords.total, 5);
    assert.equal(losses.clientsRingFull, undefined);
    const problems = texts(instanceProblems(model));
    assert.match(problems, /drops answers/);
    assert.match(problems, /cannot keep up/);
    assert.match(problems, /misses quotes/);

    for (const second of [2, 3, 4, 5, 6]) {
        model.ingest(message(second, { 'rfq-1': { ...bad, lost: 5 } }));
    }
    assert.deepEqual(instanceProblems(model), [], 'it is over');
    assert.equal(named(instances(model, 'lastSecond')[0].losses).answersDropped.total, 40);
});

test('an instance that does not say whether it is ready is not called either', () => {
    const model = modelOf({ 'rfq-1': { ready: undefined } });
    delete model.processes.get('rfq-1').counters.ready;
    assert.deepEqual(instances(model, 'lastSecond')[0].state, ['good', 'Reporting']);
    assert.deepEqual(instanceProblems(model), []);
});

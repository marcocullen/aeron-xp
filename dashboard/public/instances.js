// What the dashboard says about the RFQ instances. No DOM here, so it can be tested. The counters are those of RfqCounters and
// ClientCounters, the stages those of Stage.java, and a Java test checks that sample-rfq-instance.json has exactly these.

/** The statuses of docs/RFQ.md, "What an answer says". */
const ANSWERS = [
    ['answeredQuoted', 'Quoted'],
    ['answeredNoMatch', 'No match'],
    ['answeredNoPrice', 'No price'],
    ['answeredBusy', 'Busy'],
    ['answeredNotReady', 'Not ready'],
    ['answeredUnknownClient', 'Unknown client'],
    ['answeredBadRequest', 'Bad request'],
];
/** Always shown, even at 0: nothing lost is worth saying too. */
const LOSSES = [
    ['answersDropped', 'Answers dropped'],
    ['requestsUnreadable', 'Requests unreadable'],
    ['quotesMissed', 'Quotes missed'],
];
/** Shown once they have happened. */
const ALSO = [
    ['busyOverRate', 'Busy: client over its rate'],
    ['busyWaiting', 'Busy: too much waiting'],
    ['quotesMalformed', 'Quotes malformed'],
    ['quotesRefused', 'Quotes refused'],
    ['sessionsRefused', 'Sessions refused'],
    ['enginesLost', 'Engine streams lost'],
    ['clientsMalformed', 'Client records malformed'],
    ['clientsRefused', 'Client records refused'],
    ['clientsRingFull', 'Client records to be sent again'],
];
/** Time in which a thread had something to do. Over 85% of the time it is near its limit, as in the simulator's report. */
const THREADS = [['serviceWorkingNanos', 'Service thread at work'], ['driverWorkingNanos', 'Media Driver at work']];
const NEAR_LIMIT = 0.85;
const STAGES = [['rfq.answer', 'Answer'], ['rfq.hop', 'Engine to here'], ['rfq.shelf', 'On the shelf']];

/** All instances by name, also those that have gone. */
export function instances(model, summaryWindow) {
    return model.ofKind('rfq').sort((a, b) => a.name.localeCompare(b.name)).map((process) => instance(model, process, summaryWindow));
}

function instance(model, process, summaryWindow) {
    const { counters, rates } = process;
    const row = ([label, name]) => ({ label, name, now: rates[label] ?? null, total: counters[label] });
    const known = (rows) => rows.filter(([label]) => label in counters).map(row);
    const live = process.state === 'live';
    return {
        name: process.name,
        live,
        state: stateOf(process),
        requests: row(['requestsReceived', 'Requests']),
        // It cannot have any while nobody hears it, whatever it last said.
        sessions: live && 'sessionsOpened' in counters ? counters.sessionsOpened - counters.sessionsClosed : null,
        threads: THREADS.filter(([label]) => label in counters)
            .map(([label, name]) => ({ label, name, share: label in rates ? rates[label] / 1e9 : null })),
        answers: known(ANSWERS),
        losses: [...known(LOSSES), ...known(ALSO).filter((each) => each.total > 0),
            ...process.lostRecords > 0 ? [{ label: 'lostRecords', name: 'Timing records lost', now: null, total: process.lostRecords }] : []],
        stages: STAGES.map(([key, name]) => {
            const summary = live ? model.stage(`${process.name}|${key}`)?.[summaryWindow] : null;
            return { key, name, summary: summary?.count > 0 ? summary : null };
        }),
    };
}

/** Null if the instance does not say. */
export function isReady(process) {
    return 'ready' in process.counters ? process.state === 'live' && process.counters.ready > 0 : null;
}

function stateOf(process) {
    if (process.state === 'silent') {
        return ['critical', `Silent for ${Math.round(process.silentMillis / 1000)} s. Last known totals:`];
    }
    if (process.state === 'gone') {
        return ['critical', 'No longer reported. Last known totals:'];
    }
    return {
        true: ['good', 'Ready'],
        false: ['warning', 'Not ready. It answers once it has heard of every client'],
        null: ['good', 'Reporting'],
    }[isReady(process)];
}

/** One line about all of them, with how bad it is. */
export function overview(model) {
    const all = model.ofKind('rfq');
    if (all.length === 0) {
        return { level: 'warning', text: 'No RFQ instance has been heard from yet' };
    }
    const able = all.filter((process) => process.state === 'live' && isReady(process) !== false).length;
    const level = able === 0 ? 'critical' : able < all.length ? 'warning' : 'good';
    const alone = able === 1 ? '. If it goes too, nobody answers' : '';
    if (all.length === 1) {
        return able === 0 ? { level, text: 'The only instance heard from cannot answer' }
            : { level, text: 'One instance, and it can answer. If it goes, nobody does' };
    }
    return { level, text: able === 0 ? `None of ${all.length} instances can answer` : `${able} of ${all.length} instances can answer${alone}` };
}

/** For the list at the top of the page. That an instance is silent or gone is said there for every process. */
export function instanceProblems(model) {
    const all = model.ofKind('rfq');
    const live = all.filter((process) => process.state === 'live');
    const problems = [];
    const add = (level, text) => problems.push({ level, text });
    if (all.length > 0 && live.length === 0) {
        add('critical', 'No RFQ instance is left to answer requests.');
    }
    for (const { name, rates, ...process } of live) {
        if (isReady(process) === false) {
            add('warning', `${name} has not heard of every client yet, so it answers NOT_READY.`);
        }
        if (rates.answersDropped > 0) {
            add('warning', `${name} drops answers: a session does not take them. Its clients ask again.`);
        }
        if (rates.busyWaiting > 0) {
            add('warning', `${name} cannot keep up: requests wait over 100 ms and are answered BUSY.`);
        }
        for (const [label, what] of THREADS) {
            if (rates[label] / 1e9 > NEAR_LIMIT) {
                add('warning', `${name} is near its limit: ${what.toLowerCase()} ${Math.round(rates[label] / 1e7)}% of the time.`);
            }
        }
        if (rates.quotesMissed > 0) {
            add('warning', `${name} misses quotes. It may answer with a price up to a second old, until the next repeat.`);
        }
    }
    return problems;
}

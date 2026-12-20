// What came back, in plain words, and how old a price is. No DOM here.
import { count } from '../format.js';
import { digits, priceText, spreadTicks } from '../control/price.js';
import { decimal } from '../control/fields.js';
import { amountText, FORM_FIELD } from './request.js';

const WHICH = {
    PAIR: 'the pair', BASE_CURRENCY: 'the base currency', SIDE: 'the side', AMOUNT: 'the amount', CLIENT: 'the client',
    AGE: 'the age', SPREAD: 'the spread', MAX_RESULTS: 'the number of matches',
};

/** By status, then by reason where that makes a difference. `[level, title, text]` */
const STATUS = {
    NO_MATCH: ({ reason }) => ['info', ...{
        AMOUNT: ['No price for this much', 'There are prices, but all of them are for smaller amounts. Ask for less.'],
        CLIENT: ['More than this client may ask for', 'There are prices for this amount, but not for this client. Ask for less.'],
        AGE: ['Every price is too old', 'There are prices, but none as new as you asked for.'],
        SPREAD: ['Every price is too wide', 'There are prices for this amount, but none as tight as you asked for. Allow a wider spread.'],
    }[reason] ?? ['No match', 'There are prices, but none that fits.']],
    NO_PRICE: () => ['warning', 'No price right now',
        'Nothing can be shown for what you asked: it is switched off, it was withdrawn, or the pricing engine is silent.'],
    BAD_REQUEST: ({ reason }) => ['critical', 'The service does not accept this',
        `${WHICH[reason] ? `Something is wrong with ${WHICH[reason]}` : 'A field is unknown or out of range'}. This page and the service may be of different versions.`],
    UNKNOWN_CLIENT: ({ clientId }) => ['warning', 'Nobody knows this client', `The service has the whole list of clients, and ${clientId} is not in it.`],
    NOT_READY: () => ['warning', 'The service is still starting',
        'It has not heard the whole list of clients yet, and gives no price until it has. That takes some 6 seconds, if the control service runs.'],
    BUSY: () => ['warning', 'Too many requests', 'This client asks more often than it may, or the service is behind. Wait a moment.'],
};

/**
 * What became of a question.
 *
 * @param reply `{ status, body }` of HTTP, or `{ failed }`: `unreachable` or `timeout`
 * @return `{ kind, level, title, text, answer, problems }`. `kind` is the status of the service, or NO_ANSWER, GATEWAY_BUSY,
 *         REFUSED, DOWN or STRANGE. `answer` is null unless an instance has spoken. `problems` is by field of the form
 */
export function outcomeOf({ status, body, failed }) {
    const said = (kind, level, title, text, more) => ({ kind, level, title, text, answer: null, problems: {}, ...more });
    if (failed) {
        return failed === 'timeout'
            ? said('DOWN', 'critical', 'The gateway does not answer', 'It took the request and then said nothing. It may be stuck.')
            : said('DOWN', 'critical', 'The gateway cannot be reached', 'This page asks through it, so nothing can be asked until it runs again.');
    }
    const problems = Array.isArray(body?.problems) ? body.problems : [];
    const texts = problems.map((each) => String(each?.text)).join('. ');
    if (status === 200 && Array.isArray(body?.matches)) {
        if (body.status === 'QUOTED' && body.matches.length > 0) {
            return said('QUOTED', 'good', body.matches.length === 1 ? 'One match' : `${body.matches.length} matches, best first`, '',
                { answer: body });
        }
        if (Object.hasOwn(STATUS, body.status)) {
            return said(body.status, ...STATUS[body.status](body), { answer: body });
        }
    }
    if (status === 504 && body?.status === 'NO_ANSWER') {
        return said('NO_ANSWER', 'critical', 'No instance answered', [
            'The gateway has no connection to any instance of the RFQ service. They may be down, or still starting.',
            'One instance was asked and said nothing in time, and there was no other one to ask.',
        ][body.attempts] ?? 'Two instances were asked, one after the other, and neither said anything in time.');
    }
    if (status === 503) {
        return said('GATEWAY_BUSY', 'warning', 'The gateway is busy', `${texts || 'It did not take the request'}. Try again in a moment.`);
    }
    if (status === 400 && problems.length > 0) {
        const fields = problems.filter((each) => FORM_FIELD[each?.field]).map((each) => [FORM_FIELD[each.field], String(each.text)]);
        return said('REFUSED', 'critical', 'The gateway does not accept this', texts, { problems: Object.fromEntries(fields) });
    }
    return said('STRANGE', 'critical', 'An answer that this page does not understand',
        texts || `HTTP ${status}. Is this page served by the gateway, and of the same version?`);
}

// --- Prices

/** A client that buys pays our ask. One that sells gets our bid. */
const SIDES = { BUY: ['ask'], SELL: ['bid'], TWO_WAY: ['bid', 'ask'] };

/** A match as the table shows it. `asked` says which of the two prices are the answer. */
export function row(match, side) {
    const { pair, tickUnits, bid, ask, amount, costMilliBps } = match;
    return {
        pair, asked: SIDES[side], amount: amountText(amount),
        bid: digits(bid, tickUnits), ask: digits(ask, tickUnits), bidText: priceText(bid, tickUnits), askText: priceText(ask, tickUnits),
        spread: decimal(spreadTicks([bid, ask], tickUnits), 1, true),
        cost: decimal(costMilliBps, 3, true),
    };
}

/** The engine sends every price again within a second, so after that there is a newer one. */
const OLD_NANOS = 1e9;
/** The service itself would not use a price that it has not heard again for this long. */
const STALE_NANOS = 2.5e9;

/**
 * How old a price is now.
 *
 * @param ageNanos     when the gateway had the answer
 * @param browserNanos how long the answer took from there at most. All the browser's part, because nobody knows how much of it was
 *                     the way back. So a price is never older than we say it is
 * @param sinceMillis  since the page had the answer
 */
export function age(ageNanos, browserNanos, sinceMillis) {
    const nanos = ageNanos + browserNanos + Math.max(0, sinceMillis) * 1e6;
    const [state, level, words] = nanos < OLD_NANOS ? ['fresh', 'good', 'fresh']
        : nanos < STALE_NANOS ? ['old', 'warning', 'there is a newer one'] : ['stale', 'critical', 'stale, ask again'];
    return { nanos, state, level, words, text: ageText(nanos) };
}

/** Coarse enough to be read while it runs. */
export function ageText(nanos) {
    const seconds = nanos / 1e9;
    // Cut and not rounded, or it would turn over before its state does.
    return seconds < 60 ? `${(Math.floor(seconds * 10) / 10).toFixed(1)} s`
        : seconds < 3600 ? `${Math.floor(seconds / 60)} min` : `${count(Math.floor(seconds / 3600))} h`;
}

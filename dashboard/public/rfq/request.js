// From what is typed to what is asked: `request` in dashboard/sample-rfq.json. No DOM here.
import { decimal, millions } from '../control/fields.js';

export const ANYTHING = 'any';
const SUFFIX = { '': 0, k: 3, m: 6, bn: 9, b: 9 };
const MAX_INT = 2 ** 31 - 1;

/** The decimal point is moved as text, so nothing is ever rounded. Null if it does not come to a whole number. */
function shifted(whole, fraction, digits) {
    const rest = fraction.replace(/0+$/, '');
    return rest.length > digits ? null : Number(whole + rest.padEnd(digits, '0'));
}

/** An amount as a dealer writes it, such as 10m, 2.5M, 500k or 10,000,000. As `{ value }` or `{ problem }`. */
export function parseAmount(text) {
    const match = /^(\d{1,3}(?:,\d{3})+|\d+)(?:\.(\d+))? ?(k|m|bn|b|)$/i.exec(text.trim());
    if (!match) {
        return { problem: 'Write it as 10M, 2.5M or 500,000' };
    }
    const value = shifted(match[1].replaceAll(',', ''), match[2] ?? '', SUFFIX[match[3].toLowerCase()]);
    if (value === null) {
        return { problem: 'Must be a whole number' };
    }
    return value === 0 ? { problem: 'Must be above 0' }
        : Number.isSafeInteger(value) ? { value } : { problem: 'That is too much' };
}

/** In bps, up to three digits behind the point. Empty is no limit, 0 on the wire. */
export function parseSpread(text) {
    if (text.trim() === '') {
        return { value: 0 };
    }
    const match = /^(\d+)(?:\.(\d*))?$/.exec(text.trim());
    if (!match) {
        return { problem: 'A number of bps, or empty for no limit' };
    }
    const value = shifted(match[1], match[2] ?? '', 3);
    return value === null ? { problem: 'The smallest step is 0.001 bps' }
        : value === 0 ? { problem: 'Leave it empty for no limit' }
            : value > MAX_INT ? { problem: 'That is too wide' } : { value };
}

/** The client in an address, as in /rfq/#2. Null if it names none. */
export const idIn = (hash) => (/^#\d{1,10}$/.test(hash) ? Number(hash.slice(1)) : null);

/** What can be asked about: one pair, all with a base currency, or anything. The values are those of the form's list. */
export const baseCurrencies = (pairs) => [...new Set(pairs.map(({ symbol }) => symbol.slice(0, 3)))];
export const ofBase = (currency) => `base:${currency}`;
export const ofPair = (symbol) => `pair:${symbol}`;

/**
 * @param form `{ client, about, side, amount, spread, count }`, with the client as the gateway gave it, and text as typed
 * @return `{ request, problems }`. A problem is about a field of the form, by its name. Without any, the request is good
 */
export function read({ client, about, side, amount, spread, count }) {
    const problems = {};
    const value = (name, { value: parsed, problem }) => {
        if (problem) {
            problems[name] = problem;
        }
        return parsed;
    };
    if (!client) {
        problems.client = 'Pick a client to ask as';
    }
    const [kind, name] = about.split(':');
    const request = {
        clientId: client?.id,
        pair: kind === 'pair' ? name : null,
        baseCurrency: kind === 'base' ? name : null,
        side,
        amount: value('amount', parseAmount(amount)),
        maxSpreadMilliBps: value('spread', parseSpread(spread)),
        maxQuoteAgeMillis: 0,
        maxResults: Number(count),
    };
    return { request, problems };
}

/** Which field of the form the gateway means. */
export const FORM_FIELD = {
    clientId: 'client', pair: 'about', baseCurrency: 'about', side: 'side', amount: 'amount', maxSpreadMilliBps: 'spread', maxResults: 'count',
};

const VERB = { BUY: 'buys', SELL: 'sells', TWO_WAY: 'wants both sides for' };

/** 10000000 is 10M, and 1234 stays 1,234. */
export const amountText = (amount) => (amount % 10_000 === 0 && amount > 0 ? millions(amount) : amount.toLocaleString('en'));

/** The question, for above its answer: Gold client 2 sells 10M EUR, against anything. */
export function question({ pair, baseCurrency, side, amount, maxSpreadMilliBps }, clientName) {
    const what = pair ? `${amountText(amount)} ${pair}`
        : baseCurrency ? `${amountText(amount)} ${baseCurrency}, against anything` : `${amountText(amount)} of any base currency`;
    const limit = maxSpreadMilliBps > 0 ? `, at most ${bps(maxSpreadMilliBps)} wide` : '';
    return `${clientName} ${VERB[side]} ${what}${limit}`;
}

export const bps = (milliBps) => `${decimal(milliBps, 3, false)} bps`;

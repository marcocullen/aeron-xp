// What can be set for one client (docs/RFQ.md, section Overlays), and how two versions of it differ. Plain objects in the form of
// the service, never changed in place. On or off is not a field here either: a client is pulled or resumed, and that is never staged.
import { PIPS, check, show, showWithUnit } from '../fields.js';

/** The scope of the setting for all pairs. The other scopes are the pairs' symbols. */
export const GENERAL = 'general';

const AMOUNTS = [1, 5, 10, 25, 50, 100, 250, 500, 1000].map((each) => each * 1_000_000);
const RATES = [1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10_000];

export const FIELDS = [
    { id: 'markupTicks', key: 'markupTicks', label: 'Markup', ...PIPS, step: 1, signed: true,
        about: 'Added to each side of the tier\'s price. Negative is a discount' },
    { id: 'skewTicks', key: 'skewTicks', label: 'Skew', ...PIPS, step: 1, signed: true, about: 'Moves both sides. Positive is up' },
    { id: 'minSpreadTicks', key: 'minSpreadTicks', label: 'Min spread', ...PIPS, step: 1,
        about: 'A tighter price is widened to this, after markup and skew' },
    { id: 'maxAmount', key: 'maxAmount', label: 'Max amount', unit: 'M', digits: 6, ladder: () => AMOUNTS,
        about: 'Larger requests get no price. In base currency' },
];
/** For the client, not per pair. Its scope is the general one. */
export const RATE = { id: 'maxRequestsPerSecond', key: 'maxRequestsPerSecond', label: 'Requests', unit: 'a second', digits: 0,
    ladder: () => RATES, about: 'More than this, over all pairs, are refused as busy' };

export const hasOwn = (config, scope) => scope !== GENERAL && Object.hasOwn(config.pairs, scope);

/** What counts for a pair: its own setting, which replaces the general one completely, or the general one. */
export const overlayOf = (config, scope) => (hasOwn(config, scope) ? config.pairs[scope] : config.general);

export const valueAt = (config, scope, field) => (field === RATE ? config : overlayOf(config, scope))[field.key];

/** A copy with one value changed. A pair that has no setting of its own gets one, which is otherwise the general one. */
export function withValueAt(config, scope, field, value) {
    return field === RATE ? { ...config, [RATE.key]: value }
        : withOverlay(config, scope, { ...overlayOf(config, scope), [field.key]: value });
}

function withOverlay(config, scope, overlay) {
    return scope === GENERAL ? { ...config, general: overlay } : { ...config, pairs: { ...config.pairs, [scope]: overlay } };
}

function withoutOwn(config, symbol) {
    const { [symbol]: gone, ...pairs } = config.pairs;
    return { ...config, pairs };
}

const sameFields = (one, other) => FIELDS.every(({ key }) => one[key] === other[key]);

/** Back to the setting for all pairs. This never switches a pair on or off, so one that differs in that keeps a copy. */
export function withGeneral(config, symbol) {
    if (!hasOwn(config, symbol)) {
        return config;
    }
    const { enabled } = config.pairs[symbol];
    return enabled === config.general.enabled ? withoutOwn(config, symbol)
        : withOverlay(config, symbol, { ...config.general, enabled });
}

/** Without a setting for the pair that says the same as the general one, or a later change to that would pass it by. */
export function withoutCopy(config, symbol) {
    return hasOwn(config, symbol) && sameFields(config.pairs[symbol], config.general) ? withGeneral(config, symbol) : config;
}

/** On or off for one pair, or for the general setting and every pair with its own. */
export function switched(config, scope, enabled) {
    if (scope !== GENERAL) {
        const next = withOverlay(config, scope, { ...overlayOf(config, scope), enabled });
        return enabled ? withoutCopy(next, scope) : next;
    }
    let next = withOverlay(config, GENERAL, { ...config.general, enabled });
    for (const symbol of Object.keys(config.pairs)) {
        next = switched(next, symbol, enabled);
    }
    return next;
}

const ownPairs = (one, other) => [...new Set([...Object.keys(one.pairs), ...Object.keys(other.pairs)])].sort();

/** Whether two versions come to the same for every pair, on or off aside. */
export const sameValues = (one, other) => one[RATE.key] === other[RATE.key] && sameFields(one.general, other.general)
    && ownPairs(one, other).every((symbol) => sameFields(overlayOf(one, symbol), overlayOf(other, symbol)));

/**
 * The steps from one version to another, as `{ scope, kind, field, from, to }`. The kind is `value`; or `own`, when a pair gets a
 * setting of its own, which is then `to`; or `general`, when it loses it.
 */
export function differences(from, to) {
    const found = [];
    const values = (scope, fields) => {
        for (const field of fields) {
            const [before, after] = [valueAt(from, scope, field), valueAt(to, scope, field)];
            if (before !== after) {
                found.push({ scope, kind: 'value', field, from: before, to: after });
            }
        }
    };
    values(GENERAL, [RATE, ...FIELDS]);
    for (const symbol of ownPairs(from, to)) {
        if (!hasOwn(to, symbol)) {
            found.push({ scope: symbol, kind: 'general', field: FIELDS[0], from: from.pairs[symbol], to: null });
        } else if (hasOwn(from, symbol)) {
            values(symbol, FIELDS);
        } else {
            const field = FIELDS.find(({ key }) => to.pairs[symbol][key] !== from.general[key]) ?? FIELDS[0];
            found.push({ scope: symbol, kind: 'own', field, from: from.general, to: to.pairs[symbol] });
        }
    }
    return found;
}

/** Makes the same steps from another version. What is on stays on, and what is off stays off. */
export function applied(steps, config) {
    return steps.reduce((next, { scope, kind, field, to }) => {
        switch (kind) {
            case 'value':
                return withValueAt(next, scope, field, to);
            case 'own':
                return withOverlay(next, scope, { ...to, enabled: overlayOf(next, scope).enabled });
            default:
                return withGeneral(next, scope);
        }
    }, config);
}

/** Everything the service would refuse, as `{ scope, field, text }`. */
export const problemsIn = (config, limits) => [
    ...check(config, limits, [RATE]).map((each) => ({ scope: GENERAL, ...each })),
    ...[GENERAL, ...Object.keys(config.pairs).sort()].flatMap((scope) =>
        check(overlayOf(config, scope), limits, FIELDS).map((each) => ({ scope, ...each }))),
];

/** Markup +0.3 → +0.4 pips, for each field that differs. */
export const overlayChanges = (from, to) => FIELDS.filter(({ key }) => from[key] !== to[key])
    .map((field) => `${field.label.toLowerCase()} ${show(field, from[field.key])} → ${showWithUnit(field, to[field.key])}`);

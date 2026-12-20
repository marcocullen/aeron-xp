// The fields of docs/CONTROL.md, section 1, in the units a trader thinks in. `enabled` is not one of them: a cell is pulled or
// resumed, and that is never staged. Values stay whole numbers of the wire's unit; only text has a decimal point, and it is cut
// and padded as text, so nothing ever drifts.

const MILLIS = [0, 1, 2, 5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10_000, 30_000, 60_000].map((each) => each * 1000);
const MILLI_BPS = [0, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10_000, 20_000, 50_000, 100_000];

export const PIPS = { unit: 'pips', digits: 1, fixed: true };
const MS = { unit: 'ms', digits: 3, ladder: () => MILLIS };

const markup = (band) => ({
    id: `markupTicks.${band}`, key: 'markupTicks', band, ...PIPS, step: 1,
    about: 'Added to each side of the market, for this size',
});

/** In the order of the ticket. `step` is in the wire's unit; a `ladder` is for fields where ratios matter, not differences. */
export const FIELDS = [
    ...[0, 1, 2, 3].map(markup),
    { id: 'minSpreadTicks', key: 'minSpreadTicks', label: 'Min spread', ...PIPS, step: 1,
        about: 'A tighter price is widened to this' },
    { id: 'maxSpreadTicks', key: 'maxSpreadTicks', label: 'Max spread', ...PIPS, step: 10,
        about: 'A wider price is not shown' },
    { id: 'skewTicks', key: 'skewTicks', label: 'Skew', ...PIPS, step: 1, signed: true,
        about: 'Moves both sides. Positive is up' },
    { id: 'intervalMicros', key: 'intervalMicros', label: 'Interval', ...MS,
        about: 'At most one price in this time. 0 sends every change' },
    { id: 'breakoutMilliBps', key: 'breakoutMilliBps', label: 'Breakout', unit: 'bps', digits: 3, ladder: () => MILLI_BPS,
        about: 'A move this large skips the wait. 0 is never' },
    { id: 'breakoutFloorMicros', key: 'breakoutFloorMicros', label: 'Breakout floor', ...MS,
        about: 'A breakout never comes sooner than this' },
    { id: 'maxVolume', key: 'maxVolume', label: 'Max size', unit: 'M', digits: 6, ladder: (bands) => bands,
        about: 'Larger sizes are not shown' },
];
export const FIELD = new Map(FIELDS.map((field) => [field.id, field]));

/** 25000000 is 25M. */
export const millions = (volume) => `${decimal(volume, 6, false)}M`;

export const fieldName = (field, bandVolumes) => field.label ?? `Markup ${millions(bandVolumes[field.band])}`;

/** Inside a sentence. */
export function fieldPhrase(field, bandVolumes) {
    const name = fieldName(field, bandVolumes);
    return name.charAt(0).toLowerCase() + name.slice(1);
}

export const valueOf = (config, field) => (field.band === undefined ? config[field.key] : config[field.key][field.band]);

/** A copy of the configuration with one value changed. */
export function withValue(config, field, value) {
    if (field.band === undefined) {
        return { ...config, [field.key]: value };
    }
    return { ...config, [field.key]: config[field.key].map((old, band) => (band === field.band ? value : old)) };
}

/** Whether two configurations say the same, on or off aside. */
export const sameValues = (one, other) => FIELDS.every((field) => valueOf(one, field) === valueOf(other, field));

/** Moves the decimal point of a whole number to the left. */
export function decimal(value, digits, fixed) {
    if (digits === 0) {
        return String(value);
    }
    const text = String(Math.abs(value)).padStart(digits + 1, '0');
    const fraction = fixed ? text.slice(-digits) : text.slice(-digits).replace(/0+$/, '');
    return (value < 0 ? '-' : '') + text.slice(0, -digits) + (fraction ? `.${fraction}` : '');
}

export function show(field, value) {
    return (field.signed && value > 0 ? '+' : '') + decimal(value, field.digits, field.fixed);
}

export const showWithUnit = (field, value) => `${show(field, value)} ${field.unit}`;

/** What was typed, as `{ value }` or `{ problem }`. */
export function parse(field, text) {
    const match = /^([+\-\u2212]?)(\d*)(?:\.(\d*))?$/.exec(text.trim());
    if (!match || !(match[2] || match[3])) {
        return { problem: 'Not a number' };
    }
    const fraction = (match[3] ?? '').replace(/0+$/, '');
    if (fraction.length > field.digits) {
        return { problem: field.digits === 0 ? 'Must be a whole number'
            : `The smallest step is ${decimal(1, field.digits, true)} ${field.unit}` };
    }
    const size = Number(match[2] + fraction.padEnd(field.digits, '0'));
    // Not -0, which is a different value to some comparisons.
    return { value: size !== 0 && match[1] && match[1] !== '+' ? -size : size };
}

/** Lowest and highest allowed now. Two of them depend on another field. */
export function limitsOf(field, config, limits) {
    const [lowest, highest] = limits[field.key];
    if (field.key === 'maxSpreadTicks') {
        return [Math.max(lowest, config.minSpreadTicks), highest];
    }
    if (field.key === 'breakoutFloorMicros') {
        return [lowest, Math.min(highest, config.intervalMicros)];
    }
    return [lowest, highest];
}

/** Everything the service would refuse, as `{ field, text }`. */
export function check(config, limits, fields = FIELDS) {
    const problems = [];
    for (const field of fields) {
        const value = valueOf(config, field);
        const [lowest, highest] = limitsOf(field, config, limits);
        if (!Number.isSafeInteger(value) || value < lowest || value > highest) {
            let why = '';
            if (value >= limits[field.key][0] && value <= limits[field.key][1]) {
                why = field.key === 'maxSpreadTicks' ? ', the min spread' : ', the interval';
            }
            problems.push({ field, text: value < lowest
                ? `At least ${showWithUnit(field, lowest)}${why}`
                : `At most ${showWithUnit(field, highest)}${why}` });
        }
    }
    return problems;
}

/** One step up or down, kept inside the limits. `coarse` is ten steps, where steps are even. */
export function stepped(field, config, direction, coarse, limits, bandVolumes) {
    const value = valueOf(config, field);
    let next;
    if (field.ladder) {
        const rungs = field.ladder(bandVolumes);
        next = direction > 0 ? rungs.find((rung) => rung > value) : rungs.findLast((rung) => rung < value);
        next ??= value;
    } else {
        next = value + direction * field.step * (coarse ? 10 : 1);
    }
    const [lowest, highest] = limitsOf(field, config, limits);
    return Math.min(highest, Math.max(lowest, next));
}

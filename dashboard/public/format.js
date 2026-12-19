const UNITS = [[1e9, 's'], [1e6, 'ms'], [1e3, 'µs'], [1, 'ns']];

/** Three significant figures, in the unit that suits: 34 ns, 1.03 µs, 29.1 µs. */
export function duration(nanos) {
    if (nanos == null) {
        return '–';
    }
    // 999.6 ns is 1.00 µs, not 1000 ns.
    const [size, unit] = UNITS.find(([each]) => nanos >= each * 0.9995) ?? UNITS.at(-1);
    const value = nanos / size;
    const digits = unit === 'ns' || value >= 99.95 ? 0 : value >= 9.995 ? 1 : 2;
    return `${value.toFixed(digits)} ${unit}`;
}

/** A tick on an axis: 10 ns, 2 µs. */
export const tick = (nanos) => {
    const [size, unit] = UNITS.find(([each]) => nanos >= each * 0.9995) ?? UNITS.at(-1);
    return `${Number((nanos / size).toPrecision(2))} ${unit}`;
};

const compact = new Intl.NumberFormat('en', { notation: 'compact', minimumSignificantDigits: 3, maximumSignificantDigits: 3 });
const whole = new Intl.NumberFormat('en', { maximumFractionDigits: 0 });

/** In full under 10,000, then 20.0K, 1.20M. */
export const count = (value) => (value == null ? '–' : value < 10_000 ? whole.format(value) : compact.format(value));

export function rate(value) {
    if (value == null) {
        return '–';
    }
    return `${value > 0 && value < 10 ? value.toFixed(1) : count(value)}/s`;
}

export const clock = (millis) => new Date(millis).toLocaleTimeString('en-GB');

// Changes worth a second look before they reach clients. The service would take them: these are guards against a slip of the
// finger, not limits.
import { FIELDS, fieldName, millions, showWithUnit, valueOf } from './fields.js';
import { priceOf } from './price.js';

/** A markup or minimum spread that moves by more than this: 2 pips. */
export const LARGE_SPREAD_TICKS = 20;
/** A skew that moves by more than this: 1 pip. */
export const LARGE_SKEW_TICKS = 10;
/** A time or a breakout that becomes this many times larger or smaller. */
export const LARGE_RATIO = 10;
/** More than one tier on all pairs. */
export const MANY_CELLS = 28;

function largeChange(field, from, to) {
    const moved = Math.abs(to - from);
    switch (field.key) {
        case 'markupTicks':
        case 'minSpreadTicks':
            return moved > LARGE_SPREAD_TICKS;
        case 'skewTicks':
            return moved > LARGE_SKEW_TICKS;
        case 'intervalMicros':
        case 'breakoutFloorMicros':
        case 'breakoutMilliBps':
            // To 0 is a large change for a time, and for a breakout it only means never.
            return moved > 0 && Math.max(from, to) >= LARGE_RATIO * Math.min(from, to)
                && !(field.key === 'breakoutMilliBps' && to === 0);
        default:
            return false;
    }
}

/** What is unusual about the staged edits, as `{ cell, text }`. Cell is null when it is about all of them. */
export function unusual(desk) {
    const found = [];
    const cells = desk.stagedCells();
    if (cells.length > MANY_CELLS) {
        found.push({ cell: null, text: `Changes ${cells.length} cells at once` });
    }
    for (const cell of cells) {
        const { base, values } = cell.staged;
        const wanted = cell.wanted;
        for (const field of FIELDS.filter(({ id }) => id !== 'enabled' && values.has(id))) {
            const from = valueOf(base, field);
            const to = values.get(field.id);
            if (largeChange(field, from, to)) {
                const name = fieldName(field, desk.bandVolumes);
                found.push({ cell, text: `${name} from ${showWithUnit(field, from)} to ${showWithUnit(field, to)}` });
            }
        }
        const market = cell.pair.market?.quote;
        if (!market || !wanted.enabled) {
            continue;
        }
        const before = priceOf(market, { ...base, enabled: true }, desk.bandVolumes, cell.pair.tickUnits);
        const after = priceOf(market, wanted, desk.bandVolumes, cell.pair.tickUnits);
        const gone = desk.bandVolumes.filter((volume, band) => before[band] && !after[band]);
        if (gone.length > 0) {
            found.push({ cell, text: `No price any more for ${gone.map(millions).join(', ')}` });
        }
        const through = (quote) => quote.some((each, band) => each && market[band]
            && (each[0] >= market[band][1] || each[1] <= market[band][0]));
        if (through(after) && !through(before)) {
            found.push({ cell, text: 'Right through the market: a client could deal with us and the market at a profit' });
        }
    }
    return found;
}

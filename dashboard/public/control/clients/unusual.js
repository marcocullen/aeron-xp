// Changes to clients worth a second look, as ../unusual.js has for tiers. The service would take them.
import { showWithUnit } from '../fields.js';
import { LARGE_RATIO, LARGE_SKEW_TICKS, LARGE_SPREAD_TICKS } from '../unusual.js';
import { FIELDS, GENERAL, RATE, differences, hasOwn, valueAt } from './overlay.js';
import { fieldIn } from './words.js';

export const MANY_CLIENTS = 10;

function largeChange(field, from, to) {
    const moved = Math.abs(to - from);
    switch (field.key) {
        case 'markupTicks':
        case 'minSpreadTicks':
            return moved > LARGE_SPREAD_TICKS;
        case 'skewTicks':
            return moved > LARGE_SKEW_TICKS;
        default:
            return Math.max(from, to) >= LARGE_RATIO * Math.min(from, to);
    }
}

const DISCOUNT = 0;
const LARGE = 1;

/** What is unusual about the staged edits, worst first, as `{ level, cells, text }`. `cells` is empty when it is about all of them. */
export function unusual(book) {
    const found = new Map();
    const add = (level, client, text) => {
        const line = found.get(text) ?? { level, cells: [], text };
        line.cells.push(client);
        found.set(text, line);
    };
    const clients = book.stagedCells();
    for (const client of clients) {
        const { base, wanted } = client.staged;
        // For a pair that gains or loses its own setting, what counts is what it had and has in the end.
        const fields = new Map();
        for (const { scope, kind, field } of differences(base, wanted)) {
            (kind === 'value' ? [field] : FIELDS).forEach((each) => fields.set(`${scope}/${each.key}`, { scope, field: each }));
        }
        for (const { scope, field } of fields.values()) {
            const [from, to] = [valueAt(base, scope, field), valueAt(wanted, scope, field)];
            if (from === to) {
                continue;
            }
            const name = fieldIn(scope, field);
            if (largeChange(field, from, to)) {
                add(LARGE, client, `${name} from ${field === RATE ? from : showWithUnit(field, from)} to ${
                    field === RATE ? to : showWithUnit(field, to)}`);
            }
            if (field.key === 'markupTicks' && to < 0 && to < from) {
                const pairs = book.symbols.filter((symbol) => !hasOwn(wanted, symbol)).length;
                const where = scope === GENERAL ? `on ${pairs} ${pairs === 1 ? 'pair' : 'pairs'}` : `for ${scope}`;
                add(DISCOUNT, client, `A discount of ${showWithUnit({ ...field, signed: false }, -to)} on the tier's price ${where}`);
            }
        }
    }
    const lines = [...found.values()];
    if (clients.length > MANY_CLIENTS) {
        lines.push({ level: LARGE, cells: [], text: `Changes ${clients.length} clients at once` });
    }
    return lines.sort((a, b) => a.level - b.level);
}

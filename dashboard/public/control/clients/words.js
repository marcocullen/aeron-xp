// How the clients' page names things. No DOM here.
import { show, showWithUnit } from '../fields.js';
import { clientOf } from './book.js';
import { GENERAL, RATE, differences, overlayChanges, valueAt } from './overlay.js';

const FEW = 3;

/** Gold client 2, Gold client 2 EURUSD, or 12 clients. */
export function nameOf(cells) {
    return cells.length > FEW ? `${cells.length} clients`
        : cells.map((cell) => [clientOf(cell).name, cell.scope && cell.scope !== GENERAL ? cell.scope : null].filter(Boolean).join(' '))
            .join(', ');
}

/** The field of a scope, inside a sentence: markup, EURUSD markup. */
export const fieldIn = (scope, field) => `${scope === GENERAL ? '' : `${scope} `}${field.label.toLowerCase()}${
    field === RATE ? ' a second' : ''}`;

const unitOf = (field, value) => (field === RATE ? show(field, value) : showWithUnit(field, value));

/** What changes and to what, with the old value or null where there is not one. */
function stepInWords({ scope, kind, field, from, to }) {
    if (kind === 'value') {
        return { what: fieldIn(scope, field), from: show(field, from), to: unitOf(field, to) };
    }
    if (kind === 'own') {
        const changes = overlayChanges(from, to).join(', ');
        return { what: `${scope} gets its own setting:`, from: null, to: changes || 'the same as for all pairs' };
    }
    return { what: `${scope} goes back to the setting for`, from: null, to: 'all pairs' };
}

const sentence = ({ what, from, to }) => `${what} ${from === null ? '' : `${from} → `}${to}`;

export const clientWords = {
    noun: 'client',
    name: nameOf,
    line: (line) => ({
        where: nameOf(line.cells), title: line.cells.map(({ name }) => name).join(', '), ...stepInWords(line),
    }),
    conflict: ({ staged: { base, wanted }, config }) => ({
        theirs: differences(base, config).map((step) => sentence(stepInWords(step))),
        yours: differences(base, wanted).map((step) => sentence(stepInWords(step))),
    }),
    problem: ({ cell, scope, field, text }) => `${nameOf([cell])} ${fieldIn(scope, field)}: ${text}`,
};

/** What a field is set to, in words, for whoever cannot see the table. */
export const valueInWords = (config, scope, field) => unitOf(field, valueAt(config, scope, field));

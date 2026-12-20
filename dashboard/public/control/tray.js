// What is staged, what became of what was sent, and what is in the way.
import { $, el } from '../page.js';
import { button, write } from './blotter.js';
import { FIELDS, fieldName, fieldPhrase, show, showWithUnit, valueOf } from './fields.js';

const KINDS = { send: ['Sending', 'Sent'], pull: ['Pulling', 'Pulled'], resume: ['Resuming', 'Resumed'] };

const seconds = (millis) => `${(millis / 1000).toFixed(1)} s`;
const plural = (count, one) => `${count} ${one}${count === 1 ? '' : 's'}`;

/** As many as this are named one by one. */
const FEW = 3;

/** EURUSD Gold; EURUSD Gold, GBPUSD Silver; EURUSD, 4 tiers; Gold, 28 pairs; or so many cells. */
export function nameCells(desk, cells) {
    const tiers = new Set(cells.map((cell) => cell.tier));
    const pairs = new Set(cells.map((cell) => cell.pair.symbol));
    if (cells.length <= FEW) {
        return cells.map((cell) => `${cell.pair.symbol} ${desk.tierLabel(cell.tier)}`).join(', ');
    }
    if (pairs.size === 1) {
        return `${cells[0].pair.symbol}, ${tiers.size} tiers`;
    }
    return tiers.size === 1 ? `${desk.tierLabel(cells[0].tier)}, ${pairs.size} pairs` : plural(cells.length, 'cell');
}

/** Every one of them, a line for each tier. */
export function listCells(desk, cells) {
    return desk.tiers.map(({ id, label }) => [label, cells.filter((cell) => cell.tier === id)]).filter(([, some]) => some.length > 0)
        .map(([label, some]) => `${label}: ${some.map((cell) => cell.pair.symbol).join(', ')}`);
}

/** How the panel names its cells and their edits. The clients' page has words of its own. */
export const cellWords = (desk) => ({
    noun: 'cell',
    name: (cells) => nameCells(desk, cells),
    /** A line of the summary: what it is about, what changes, all of them, and the old and new value. */
    line: ({ field, tier, from, to, cells }) => {
        const symbols = cells.map((cell) => cell.pair.symbol);
        return {
            where: symbols.length > 3 ? `${symbols.length} pairs` : symbols.join(', '),
            what: `${desk.tierLabel(tier)} ${fieldPhrase(field, desk.bandVolumes)}`,
            title: symbols.join(', '), from: show(field, from), to: showWithUnit(field, to),
        };
    },
    /** What someone else did, and what is staged here. On or off is never a conflict, so there is always something. */
    conflict: ({ staged: { base, values }, config }) => ({
        theirs: FIELDS.filter((field) => valueOf(base, field) !== valueOf(config, field))
            .map((field) => `${fieldName(field, desk.bandVolumes)} ${show(field, valueOf(base, field))} → ${
                showWithUnit(field, valueOf(config, field))}`),
        yours: FIELDS.filter(({ id }) => values.has(id))
            .map((field) => `${fieldName(field, desk.bandVolumes)} → ${showWithUnit(field, values.get(field.id))}`),
    }),
    problem: ({ cell, field, text }) => `${nameCells(desk, [cell])} ${fieldPhrase(field, desk.bandVolumes)}: ${text}`,
});

/** A line about something sent, as `{ level, text }`. */
export function tell(desk, entry, now, words = cellWords(desk)) {
    const [doing, done] = KINDS[entry.kind];
    const what = words.name(entry.cells);
    const waited = seconds(now - entry.at);
    switch (entry.state) {
        case 'sending':
            return { level: 'info', text: `${doing} ${what}. ${entry.text || 'Waiting for the answer'}, ${waited}` };
        case 'pending': {
            const left = entry.waiting.size === entry.cells.length ? '' : ` ${entry.waiting.size} of ${entry.cells.length} left,`;
            return { level: 'warning', text: `${done} ${what}. Pending,${left} ${waited}` };
        }
        case 'live':
            return {
                level: 'good', text: `${done} ${what}. ${entry.kind === 'pull' ? 'Off' : 'Live'} after ${seconds(entry.tookMillis)}`,
            };
        default:
            return { level: 'critical', text: `Not ${done.toLowerCase()}: ${what}. ${entry.text}` };
    }
}

export class Tray {
    /** @param on `go(cell, line)`, with a line of the summary or a problem, and `changed()`. */
    constructor(desk, on, words = cellWords(desk)) {
        Object.assign(this, { desk, on, words });
        $('discard').addEventListener('click', () => {
            desk.discard();
            on.changed();
        });
    }

    draw(streamLive, note) {
        const { desk } = this;
        const staged = desk.stagedCells();
        const lines = desk.summary();
        const typed = desk.cells().some((cell) => cell.typed.size > 0);
        const why = desk.whyNotSend(streamLive);
        const changes = lines.reduce((total, line) => total + line.cells.length, 0);
        write($('tray-title'), changes === 0 ? 'Staged' : `Staged: ${plural(changes, 'change')} in ${plural(staged.length, this.words.noun)}`);
        write($('why-not'), why === null || (staged.length === 0 && !typed) ? '' : why);
        $('send').disabled = why !== null;
        $('discard').disabled = desk.sending || (staged.length === 0 && !typed);
        this.#drawSent(note);
        this.#drawList(lines);
    }

    #drawSent(note) {
        const entry = this.desk.log[0];
        const told = note ? { level: 'info', text: note } : entry ? tell(this.desk, entry, Date.now(), this.words)
            : { level: 'none', text: 'Nothing sent from this page yet' };
        const line = $('sent');
        if (line.dataset.level !== told.level || line.childNodes.length !== 2) {
            line.dataset.level = told.level;
            line.replaceChildren(el('span', `mark ${told.level}`), el('span'));
        }
        write(line.lastChild, told.text);
        line.title = told.text;
        // Read out once for each step, and not each tenth of a second that it waits.
        line.setAttribute('aria-live', told.level === 'warning' || entry?.state === 'sending' ? 'off' : 'polite');
    }

    #drawList(lines) {
        const { desk, words } = this;
        const conflicts = desk.conflicts().map((cell) => ({ cell, ...words.conflict(cell) }));
        const problems = desk.problems().map((problem) => ({ problem, text: words.problem(problem) }));
        const changes = lines.map((line) => ({ line, words: words.line(line) }));
        const key = JSON.stringify([desk.sending,
            conflicts.map(({ cell, theirs, yours }) => [words.name([cell]), cell.config.revision, theirs, yours]),
            problems.map(({ text }) => text), changes.map((each) => each.words)]);
        const list = $('staged');
        if (list.dataset.key === key) {
            return;
        }
        list.dataset.key = key;
        list.replaceChildren(...conflicts.map((each) => this.#conflict(each)), ...problems.map((each) => this.#problem(each)),
            ...changes.map((each) => this.#line(each)));
        if (list.childElementCount === 0) {
            list.append(el('li', 'sub empty', 'Changes wait here until you send them. They go as one request: all or none.'));
        }
    }

    #conflict({ cell, theirs, yours }) {
        const settle = (how) => () => {
            how();
            this.on.changed();
        };
        const keep = button('Keep mine on top', '', settle(() => cell.rebase()));
        const drop = button('Drop mine', '', settle(() => this.desk.discard([cell])));
        return el('li', 'conflict', el('span', 'mark critical'), el('span', 'what',
            el('b', '', `${this.words.name([cell])} was changed by someone else`),
            el('span', '', `Theirs: ${theirs.join(', ')}`), el('span', '', `Yours: ${yours.join(', ')}`)),
            el('span', 'buttons', keep, drop));
    }

    #problem({ problem, text }) {
        const go = button(text, 'plain', () => this.on.go(problem.cell, problem));
        return el('li', 'problem', el('span', 'mark critical'), go);
    }

    #line({ line, words: { where, what, title, from, to } }) {
        const go = button('', 'plain', () => this.on.go(line.cells[0], line));
        go.append(el('b', '', where), ` ${what} `, ...from === null ? [] : [el('s', '', from), ' → '], el('b', '', to));
        go.title = title;
        const drop = button('✕', 'cross', () => {
            this.desk.drop(line);
            this.on.changed();
        });
        drop.disabled = this.desk.sending;
        drop.setAttribute('aria-label', `Drop ${go.textContent}`);
        return el('li', '', go, drop);
    }
}

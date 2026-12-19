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

/** A line about something sent, as `{ level, text }`. */
export function tell(desk, entry, now) {
    const [doing, done] = KINDS[entry.kind];
    const what = nameCells(desk, entry.cells);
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
    /** @param on `go(cell, fieldId)` and `changed()`. */
    constructor(desk, on) {
        this.desk = desk;
        this.on = on;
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
        write($('tray-title'), changes === 0 ? 'Staged' : `Staged: ${plural(changes, 'change')} in ${plural(staged.length, 'cell')}`);
        write($('why-not'), why === null || (staged.length === 0 && !typed) ? '' : why);
        $('send').disabled = why !== null;
        $('discard').disabled = desk.sending || (staged.length === 0 && !typed);
        this.#drawSent(note);
        this.#drawList(lines);
    }

    #drawSent(note) {
        const entry = this.desk.log[0];
        const told = note ? { level: 'info', text: note } : entry ? tell(this.desk, entry, Date.now())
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
        const { desk } = this;
        const conflicts = desk.conflicts();
        const problems = desk.problems();
        const key = JSON.stringify([desk.sending,
            conflicts.map((cell) => [cell.pair.symbol, cell.tier, cell.config.revision, [...cell.staged.values]]),
            problems.map(({ cell, field, text }) => [cell.pair.symbol, cell.tier, field.id, text]),
            lines.map((line) => [line.field.id, line.tier, line.from, line.to, line.cells.map((cell) => cell.pair.symbol)])]);
        const list = $('staged');
        if (list.dataset.key === key) {
            return;
        }
        list.dataset.key = key;
        list.replaceChildren(...conflicts.map((cell) => this.#conflict(cell)), ...problems.map((each) => this.#problem(each)),
            ...lines.map((line) => this.#line(line)));
        if (list.childElementCount === 0) {
            list.append(el('li', 'sub empty', 'Changes wait here until you send them. They go as one request: all or none.'));
        }
    }

    #conflict(cell) {
        const { desk } = this;
        const { base, values } = cell.staged;
        // On or off is never a conflict, so there is always something here.
        const theirs = FIELDS.filter((field) => valueOf(base, field) !== valueOf(cell.config, field))
            .map((field) => `${fieldName(field, desk.bandVolumes)} ${show(field, valueOf(base, field))} → ${
                showWithUnit(field, valueOf(cell.config, field))}`);
        const yours = FIELDS.filter(({ id }) => values.has(id))
            .map((field) => `${fieldName(field, desk.bandVolumes)} → ${showWithUnit(field, values.get(field.id))}`);
        const settle = (how) => () => {
            how();
            this.on.changed();
        };
        const keep = button('Keep mine on top', '', settle(() => cell.rebase()));
        const drop = button('Drop mine', '', settle(() => desk.discard([cell])));
        return el('li', 'conflict', el('span', 'mark critical'), el('span', 'what',
            el('b', '', `${nameCells(desk, [cell])} was changed by someone else`),
            el('span', '', `Theirs: ${theirs.join(', ')}`), el('span', '', `Yours: ${yours.join(', ')}`)),
            el('span', 'buttons', keep, drop));
    }

    #problem({ cell, field, text }) {
        const go = button(`${nameCells(this.desk, [cell])} ${fieldPhrase(field, this.desk.bandVolumes)}: ${text}`, 'plain',
            () => this.on.go(cell, field.id));
        return el('li', 'problem', el('span', 'mark critical'), go);
    }

    #line({ field, tier, from, to, cells }) {
        const { desk } = this;
        const symbols = cells.map((cell) => cell.pair.symbol);
        const where = symbols.length > 3 ? `${symbols.length} pairs` : symbols.join(', ');
        const go = button('', 'plain', () => this.on.go(cells[0], field.id));
        go.append(el('b', '', where), ` ${desk.tierLabel(tier)} ${fieldPhrase(field, desk.bandVolumes)} `,
            el('s', '', show(field, from)), ' → ', el('b', '', showWithUnit(field, to)));
        go.title = symbols.join(', ');
        const drop = button('✕', 'cross', () => {
            cells.forEach((cell) => desk.unstage(cell, field.id));
            this.on.changed();
        });
        drop.disabled = desk.sending;
        drop.setAttribute('aria-label', `Drop ${go.textContent}`);
        return el('li', '', go, drop);
    }
}

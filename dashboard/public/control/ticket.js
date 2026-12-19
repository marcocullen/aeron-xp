// The selected pair: its tiers side by side, with every field that can be changed and the price of every size.
import { rate } from '../format.js';
import { $, el } from '../page.js';
import { button, label, pips, write } from './blotter.js';
import { GROUPS } from './desk.js';
import { FIELD, FIELDS, fieldName, fieldPhrase, limitsOf, millions, show, showWithUnit, valueOf } from './fields.js';
import { digits, priceText, spreadTicks } from './price.js';

/** What the service measured, under the field that drives it. */
const MEASURED = {
    intervalMicros: ['quotes/s', 'quotesPerSecond'],
    breakoutMilliBps: ['breakouts/s', 'breakoutsPerSecond'],
};

/** What we found, or else what the service said. */
const problemWith = (cell, field, found) => found.find((each) => each.field === field)
    ?? cell.refused.find((each) => each.field === field.key);

export class Ticket {
    /** The field that Enter opens and Copy copies. */
    field = 'markupTicks.0';
    #views = new Map();
    #bands = [];
    #names = new Map();

    /** @param on `select(symbol, tier)`, `leave()`, `changed()`, `pull(cells)`, `resume(cells)` and `copied(text)`. */
    constructor(desk, on) {
        this.desk = desk;
        this.on = on;
        $('pull-pair').addEventListener('click', () => on.pull(this.pair.cells));
        $('resume-pair').addEventListener('click', () => on.resume(this.pair.cells));
        $('copy').addEventListener('click', () => this.#copy());
    }

    get cell() {
        return this.pair.cells.find((cell) => cell.tier === this.tier);
    }

    focus() {
        const input = this.#views.get(this.tier).inputs.get(this.field);
        input.element.focus();
        input.element.select?.();
    }

    draw({ symbol, tier }, streamLive) {
        const pair = this.desk.pair(symbol);
        // With the whole pair selected, a field still belongs to one tier: the last one.
        const moved = this.pair !== pair;
        this.pair = pair;
        this.tier = tier || this.tier || this.desk.tiers[0].id;
        if (this.#views.size !== this.desk.tiers.length) {
            this.#build();
        }
        this.#drawTitle(streamLive);
        $('ticket').classList.toggle('edited', pair.cells.some((cell) => cell.staged));
        for (const cell of pair.cells) {
            this.#drawTier(cell, this.#views.get(cell.tier), streamLive, moved);
        }
        this.#drawFieldBar();
    }

    // --- Built once

    #build() {
        const heads = this.desk.tiers.map(({ id, label: name }) => {
            const view = { inputs: new Map(), measured: new Map(), ladder: [], mark: el('span', 'mark'), state: el('span') };
            view.pull = button('Pull', 'pull', () => this.on.pull([this.pair.cells.find((cell) => cell.tier === id)]));
            view.resume = button('Resume', '', () => this.on.resume([this.pair.cells.find((cell) => cell.tier === id)]));
            view.head = el('th', '', el('b', '', name), el('span', 'state', view.mark, view.state), view.pull, view.resume);
            view.head.scope = 'col';
            this.#views.set(id, view);
            return view.head;
        });
        const rows = [];
        for (const field of FIELDS) {
            const name = el('th', '', fieldName(field, this.desk.bandVolumes), ...field.unit ? [el('span', 'unit', field.unit)] : []);
            name.scope = 'row';
            name.title = field.about;
            this.#names.set(field.id, name);
            rows.push(el('tr', '', name, ...this.desk.tiers.map(({ id }) => this.#buildField(field, id))));
            if (field.key in MEASURED) {
                const measured = el('th', 'sub', MEASURED[field.key][0]);
                measured.scope = 'row';
                rows.push(el('tr', 'measured', measured, ...this.desk.tiers.map(({ id }) => {
                    const cell = el('td');
                    this.#views.get(id).measured.set(field.key, cell);
                    return cell;
                })));
            }
        }
        const ladder = this.desk.bandVolumes.map((volume, band) => {
            const name = el('th', '', millions(volume), el('span', 'unit', el('span', '', 'now'), el('span', '', 'staged')));
            name.scope = 'row';
            return el('tr', 'band', name, ...this.desk.tiers.map(({ id }) => {
                const view = { now: el('span', 'now'), next: el('span', 'next') };
                view.element = el('td', '', view.now, view.next);
                this.#views.get(id).ladder[band] = view;
                return view.element;
            }));
        });
        const table = $('ticket');
        table.replaceChildren(el('thead', '', el('tr', '', el('td'), ...heads)), el('tbody', '', ...rows),
            el('tbody', 'ladder', ...ladder));
        $('copy-to').replaceChildren(...GROUPS.map(({ id, label: name }) => {
            const option = el('option', '', name);
            option.value = id;
            return option;
        }));
    }

    #buildField(field, tier) {
        const cell = () => this.pair.cells.find((each) => each.tier === tier);
        const step = (direction, coarse) => {
            this.desk.step(cell(), field.id, direction, coarse);
            this.on.changed();
        };
        const choose = () => {
            this.field = field.id;
            this.on.select(this.pair.symbol, tier);
        };
        const view = { was: el('s', 'was') };
        if (field.id === 'enabled') {
            const toggle = () => {
                choose();
                this.desk.stage(cell(), field.id, !cell().wanted.enabled);
                this.on.changed();
            };
            view.element = button('', 'switch', toggle);
            view.element.setAttribute('role', 'switch');
            view.holder = el('td', '', el('span', 'field', view.was, view.element));
        } else {
            const input = el('input');
            Object.assign(input, { type: 'text', inputMode: 'decimal', autocomplete: 'off', spellcheck: false });
            input.setAttribute('role', 'spinbutton');
            input.addEventListener('input', () => {
                this.desk.type(cell(), field.id, input.value);
                this.on.changed();
            });
            const stepper = (text, direction) => {
                const each = button(text, 'step', (event) => {
                    choose();
                    step(direction, event.shiftKey);
                });
                each.tabIndex = -1;
                each.setAttribute('aria-hidden', 'true');
                return each;
            };
            view.element = input;
            view.holder = el('td', '', el('span', 'field', view.was, stepper('−', -1), input, stepper('+', 1)));
        }
        view.element.addEventListener('focus', () => {
            // What Esc goes back to.
            view.before = cell().isStaged(field.id) ? valueOf(cell().wanted, field) : null;
            choose();
        });
        view.element.addEventListener('blur', () => this.on.changed());
        view.element.addEventListener('keydown', (event) => this.#key(event, field, tier, view, step));
        this.#views.get(tier).inputs.set(field.id, view);
        return view.holder;
    }

    #key(event, field, tier, view, step) {
        if (event.ctrlKey || event.metaKey) {
            return;
        }
        const cell = this.pair.cells.find((each) => each.tier === tier);
        const up = { ArrowUp: 1, ArrowDown: -1 }[event.key];
        if (event.altKey) {
            const move = { ArrowUp: [-1, 0], ArrowDown: [1, 0], ArrowLeft: [0, -1], ArrowRight: [0, 1] }[event.key];
            if (move) {
                event.preventDefault();
                this.#move(field, tier, ...move);
            }
        } else if (up && field.unit) {
            event.preventDefault();
            step(up, event.shiftKey);
        } else if (event.key === 'Escape') {
            event.preventDefault();
            if (view.before === null) {
                this.desk.unstage(cell, field.id);
            } else {
                this.desk.stage(cell, field.id, view.before);
            }
            this.on.changed();
            this.on.leave();
        } else if (event.key === 'Enter' && field.unit) {
            event.preventDefault();
            this.on.leave();
        }
    }

    #move(field, tier, down, right) {
        const row = FIELDS.indexOf(field) + down;
        const column = this.desk.tiers.findIndex(({ id }) => id === tier) + right;
        if (FIELDS[row] && this.desk.tiers[column]) {
            const input = this.#views.get(this.desk.tiers[column].id).inputs.get(FIELDS[row].id).element;
            input.focus();
            input.select?.();
        }
    }

    // --- Drawn with each message

    #drawTitle(streamLive) {
        const { symbol, market, tickUnits, cells } = this.pair;
        const quote = market?.quote?.[0];
        write($('ticket-symbol'), symbol);
        write($('ticket-market'), quote ? `${priceText(quote[0], tickUnits)} / ${priceText(quote[1], tickUnits)}` : 'No market');
        $('ticket-market').classList.toggle('old', this.desk.isMarketOld(this.pair, streamLive));
        $('resume-pair').disabled = !streamLive || this.desk.toResume(cells).length === 0;
        label($('pull-pair'), `Pull ${symbol} on all tiers`);
        label($('resume-pair'), `Resume ${symbol} on all tiers`);
    }

    #drawTier(cell, view, streamLive, moved) {
        const name = `${cell.pair.symbol} ${this.desk.tierLabel(cell.tier)}`;
        const state = this.desk.stateOf(cell, streamLive);
        view.mark.className = `mark ${state.level}`;
        write(view.state, state.text);
        view.head.classList.toggle('current', cell.tier === this.tier);
        const on = cell.config.enabled;
        view.pull.hidden = !on;
        view.resume.hidden = on;
        view.resume.disabled = !streamLive || this.desk.toResume([cell]).length === 0;
        label(view.pull, `Pull ${name}`);
        label(view.resume, `Resume ${name}`);

        const wanted = cell.wanted;
        const problems = this.desk.problemsOf(cell);
        for (const field of FIELDS) {
            this.#drawField(cell, field, view.inputs.get(field.id), wanted, problems, name, moved);
        }
        const old = this.desk.isOld(cell, streamLive);
        for (const [key, [, rateName]] of Object.entries(MEASURED)) {
            write(view.measured.get(key), old || cell.ageMillis === null ? '–' : rate(cell[rateName]));
        }
        this.#drawLadder(cell, view, old, streamLive);
    }

    #drawField(cell, field, view, wanted, problems, name, moved) {
        const value = valueOf(wanted, field);
        const staged = cell.isStaged(field.id);
        const problem = problemWith(cell, field, problems);
        const base = cell.staged?.base ?? cell.config;
        view.holder.className = [staged ? 'changed' : '', problem ? 'wrong' : ''].filter(Boolean).join(' ');
        write(view.was, staged ? show(field, valueOf(base, field)) : '');
        view.was.title = staged ? `Now ${showWithUnit(field, valueOf(base, field))}` : '';
        label(view.element, `${name} ${fieldName(field, this.desk.bandVolumes)}${field.unit ? `, ${field.unit}` : ''}${
            staged ? `, changed from ${show(field, valueOf(base, field))}` : ''}`);
        if (field.id === 'enabled') {
            write(view.element, show(field, value));
            view.element.setAttribute('aria-checked', String(value));
            return;
        }
        const input = view.element;
        const text = cell.typed.get(field.id) ?? show(field, value);
        // What is being typed is left alone, unless it was changed by a step.
        const typing = document.activeElement === input && !moved && this.desk.sameText(cell, field.id, input.value);
        if (!typing && input.value !== text) {
            input.value = text;
        }
        input.readOnly = this.desk.sending;
        input.setAttribute('aria-invalid', String(Boolean(problem)));
        input.setAttribute('aria-valuenow', value);
        input.setAttribute('aria-valuetext', showWithUnit(field, value));
    }

    #drawLadder(cell, view, old, streamLive) {
        const { tickUnits } = cell.pair;
        const next = cell.staged ? this.desk.preview(cell, streamLive) : null;
        this.desk.bandVolumes.forEach((_, band) => {
            const { element, now, next: nextLine } = view.ladder[band];
            element.classList.toggle('old', old);
            this.#writeQuote(now, cell.quote?.[band] ?? null, tickUnits);
            if (!cell.staged) {
                nextLine.replaceChildren();
            } else if (next === null) {
                write(nextLine, 'No market');
            } else {
                this.#writeQuote(nextLine, next[band], tickUnits);
            }
        });
    }

    #writeQuote(element, quote, tickUnits) {
        const key = String(quote);
        if (element.dataset.key === key && element.firstChild) {
            return;
        }
        element.dataset.key = key;
        if (!quote) {
            element.replaceChildren('No price');
            return;
        }
        const price = (each) => {
            const { big, pips: middle, tenth } = digits(each, tickUnits);
            return el('span', 'price', big, el('span', 'pips', middle), tenth);
        };
        element.replaceChildren(price(quote[0]), price(quote[1]));
        element.title = `Spread ${pips(spreadTicks(quote, tickUnits))} pips`;
    }

    #drawFieldBar() {
        const { cell } = this;
        const field = FIELD.get(this.field);
        const problem = problemWith(cell, field, this.desk.problemsOf(cell));
        const name = `${this.desk.tierLabel(cell.tier)} ${fieldPhrase(field, this.desk.bandVolumes)}`;
        const [lowest, highest] = field.unit ? limitsOf(field, cell.wanted, this.desk.limits) : [];
        const range = field.unit ? ` ${show(field, lowest)} to ${showWithUnit(field, highest)}` : '';
        const note = $('field-note');
        const text = problem ? `${name}: ${problem.text}` : `${name}: ${field.about}.${range}`;
        if (note.title !== text) {
            note.title = text;
            note.replaceChildren(...problem ? [el('span', 'mark critical'), text]
                : [el('b', '', name), ` ${field.about}.${range}`]);
        }
        $('copy').disabled = this.desk.sending || cell.typed.has(field.id);
        label($('copy'), `Copy ${name}, ${showWithUnit(field, valueOf(cell.wanted, field))}, to the group`);
        for (const [id, row] of this.#names) {
            row.classList.toggle('current', id === this.field);
        }
    }

    #copy() {
        const group = GROUPS.find(({ id }) => id === $('copy-to').value);
        const field = FIELD.get(this.field);
        const changed = this.desk.copy(this.cell, this.field, group.id);
        const value = showWithUnit(field, valueOf(this.cell.wanted, field));
        const what = `${this.desk.tierLabel(this.tier)} ${fieldPhrase(field, this.desk.bandVolumes)} ${value}`;
        this.on.copied(changed > 0 ? `${what}: staged on ${changed} more` : `${what}: already so on ${group.label}`);
    }
}

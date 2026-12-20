// The selected client: the setting for all pairs, and below it what counts for each pair. Built once.
import { $, el } from '../../page.js';
import { button, label, write } from '../blotter.js';
import { limitsOf, show } from '../fields.js';
import { FIELDS, GENERAL, RATE, differences, hasOwn, overlayOf, valueAt, withGeneral } from './overlay.js';
import { fieldIn, valueInWords } from './words.js';

const capital = (text) => text.charAt(0).toUpperCase() + text.slice(1);

export class Ticket {
    /** The field that Enter opens. */
    at = { scope: GENERAL, field: FIELDS[0] };
    #rows = new Map();
    #client = null;

    /** @param on `leave()`, `changed()`, `pull(target)` and `resume(target)`. */
    constructor(book, on) {
        Object.assign(this, { book, on });
        $('pull-client').addEventListener('click', () => on.pull(book.selected.target()));
        $('resume-client').addEventListener('click', () => on.resume(book.selected.target()));
        this.rate = this.#buildField(GENERAL, RATE);
        $('rate').firstElementChild.after(el('span', 'field', this.rate.input));
    }

    focus({ scope, field } = this.at) {
        const { input } = this.#view(scope, field) ?? this.rate;
        input.focus();
        input.select();
    }

    #view(scope, field) {
        return field === RATE ? this.rate : this.#rows.get(scope)?.fields.get(field);
    }

    draw(streamLive) {
        const { book } = this;
        const client = book.selected;
        const moved = client !== this.#client;
        this.#client = client;
        if (this.#rows.size !== book.symbols.length + 1) {
            this.#build();
        }
        const state = book.stateOf(client, GENERAL, streamLive);
        write($('client-name'), client.name);
        write($('client-about'), `${book.tierLabel(client.tier)}, id ${client.id}`);
        $('client-mark').className = `mark ${state.level}`;
        write($('client-state'), state.text);
        label($('pull-client'), `Pull ${client.name}, all pairs`);
        label($('resume-client'), `Resume ${client.name}, all pairs`);
        $('resume-client').disabled = !streamLive || book.toResume([client.target()]).length === 0;

        const problems = book.problemsOf(client);
        this.#drawField(this.rate, problems, moved);
        for (const [scope, row] of this.#rows) {
            this.#drawRow(scope, row, problems, streamLive, moved);
        }
        this.#drawNote(problems);
    }

    // --- Built once

    #build() {
        const head = (text, unit) => {
            const cell = el('th', '', text, ...unit ? [el('span', 'unit', unit)] : []);
            cell.scope = 'col';
            return cell;
        };
        $('ticket').replaceChildren(
            el('thead', '', el('tr', '', head('Pair'), ...FIELDS.map((field) => head(field.label, field.unit)), head('State'), el('td'))),
            el('tbody', '', ...[GENERAL, ...this.book.symbols].map((scope) => this.#buildRow(scope))));
    }

    #buildRow(scope) {
        const target = () => this.book.selected.target(scope);
        const row = { fields: new Map(FIELDS.map((field) => [field, this.#buildField(scope, field)])), mark: el('span', 'mark'),
            state: el('span') };
        row.name = el('th', '', scope === GENERAL ? 'All pairs' : scope);
        row.name.scope = 'row';
        row.holders = new Map([...row.fields].map(([field, { input }]) => [field, el('td', '', el('span', 'field', input))]));
        const buttons = el('td', 'acts');
        if (scope !== GENERAL) {
            row.pull = button('Pull', 'pull', () => this.on.pull(target()));
            row.resume = button('Resume', '', () => this.on.resume(target()));
            row.drop = button('As all', '', () => {
                this.book.useGeneral(this.book.selected, scope);
                this.on.changed();
            });
            row.drop.title = `${scope} follows the setting for all pairs again`;
            buttons.append(row.drop, row.pull, row.resume);
        }
        row.element = el('tr', scope === GENERAL ? 'all' : '', row.name, ...row.holders.values(),
            el('td', 'state', row.mark, row.state), buttons);
        this.#rows.set(scope, row);
        return row.element;
    }

    #buildField(scope, field) {
        const input = el('input');
        Object.assign(input, { type: 'text', inputMode: 'decimal', autocomplete: 'off', spellcheck: false });
        input.setAttribute('role', 'spinbutton');
        const view = { scope, field, input, before: null };
        input.addEventListener('input', () => {
            this.book.type(this.book.selected, scope, field, input.value);
            this.on.changed();
        });
        input.addEventListener('focus', () => {
            this.at = { scope, field };
            // What Esc goes back to.
            view.before = valueAt(this.book.selected.wanted, scope, field);
            this.on.changed();
        });
        input.addEventListener('blur', () => this.on.changed());
        input.addEventListener('keydown', (event) => this.#key(event, view));
        return view;
    }

    #key(event, { scope, field, before }) {
        if (event.ctrlKey || event.metaKey) {
            return;
        }
        const { book } = this;
        const up = { ArrowUp: 1, ArrowDown: -1 }[event.key];
        const move = { ArrowUp: [-1, 0], ArrowDown: [1, 0], ArrowLeft: [0, -1], ArrowRight: [0, 1] }[event.key];
        if (event.altKey) {
            if (move) {
                event.preventDefault();
                this.#move(scope, field, ...move);
            }
        } else if (up) {
            event.preventDefault();
            book.step(book.selected, scope, field, up, event.shiftKey);
            this.on.changed();
        } else if (event.key === 'Escape') {
            event.preventDefault();
            book.stage(book.selected, scope, field, before);
            this.on.changed();
            this.on.leave();
        } else if (event.key === 'Enter') {
            event.preventDefault();
            this.on.leave();
        } else if (event.key.toLowerCase() === 'p') {
            // Never part of a number, and somebody in a hurry means it.
            event.preventDefault();
            if (!event.repeat) {
                this.on.pull(book.selected.target(scope));
            }
        }
    }

    #move(scope, field, down, right) {
        const scopes = [...this.#rows.keys()];
        const next = { scope: scopes[scopes.indexOf(scope) + down], field: FIELDS[FIELDS.indexOf(field) + right] };
        if (field !== RATE && next.scope && next.field) {
            this.focus(next);
        } else if (field === RATE && down > 0) {
            this.focus({ scope: GENERAL, field: FIELDS[0] });
        } else if (down < 0) {
            this.focus({ scope: GENERAL, field: RATE });
        }
    }

    // --- Drawn again

    #drawRow(scope, row, problems, streamLive, moved) {
        const { book } = this;
        const client = book.selected;
        const own = hasOwn(client.wanted, scope);
        const was = hasOwn(client.staged?.base ?? client.config, scope);
        for (const [field, view] of row.fields) {
            const staged = this.#drawField(view, problems, moved);
            row.holders.get(field).className = staged;
        }
        row.element.className = [scope === GENERAL ? 'all' : own ? 'own' : 'follows',
            own !== was ? 'changed-own' : ''].filter(Boolean).join(' ');
        if (scope === GENERAL) {
            const general = client.config.general.enabled;
            row.mark.className = `mark ${general ? 'none' : 'off'}`;
            write(row.state, general ? 'On' : 'Off');
            return;
        }
        const state = book.stateOf(client, scope, streamLive);
        row.mark.className = `mark ${state.level}`;
        write(row.state, state.text);
        label(row.pull, `Pull ${client.name} ${scope}`);
        label(row.resume, `Resume ${client.name} ${scope}`);
        const off = !overlayOf(client.config, scope).enabled;
        row.resume.classList.toggle('unused', !off);
        row.resume.disabled = !streamLive || book.toResume([client.target(scope)]).length === 0;
        // A pair that is off keeps its own setting. So when the rest is as for all pairs, there is nothing to go back to.
        const goesBack = own && differences(client.wanted, withGeneral(client.wanted, scope)).length > 0;
        row.drop.classList.toggle('unused', !goesBack);
        row.drop.disabled = book.sending;
    }

    /** Returns the class for what holds the field. */
    #drawField(view, problems, moved) {
        const { book } = this;
        const { scope, field, input } = view;
        const client = book.selected;
        const value = valueAt(client.wanted, scope, field);
        const staged = book.isStaged(client, scope, field);
        const problem = problemWith(client, scope, field, problems);
        const text = book.typed(client, scope, field) ?? show(field, value);
        // What is being typed is left alone, unless it was changed by a step.
        const typing = document.activeElement === input && !moved && book.sameText(client, scope, field, input.value);
        if (!typing && input.value !== text) {
            input.value = text;
        }
        if (moved) {
            view.before = value;
        }
        const was = staged ? `Now ${valueInWords(client.staged.base, scope, field)}` : '';
        input.title = problem?.text ?? was;
        input.readOnly = book.sending;
        input.setAttribute('aria-invalid', String(Boolean(problem)));
        input.setAttribute('aria-valuenow', value);
        input.setAttribute('aria-valuetext', valueInWords(client.wanted, scope, field));
        label(input, `${capital(fieldIn(scope, field))}, ${field.unit}${staged ? `, changed. ${was}` : ''}`);
        const name = [staged ? 'changed' : '', problem ? 'wrong' : ''].filter(Boolean).join(' ');
        if (field === RATE) {
            $('rate').className = name;
        }
        return name;
    }

    #drawNote(problems) {
        const { scope, field } = this.at;
        const { wanted } = this.book.selected;
        const problem = problemWith(this.book.selected, scope, field, problems);
        const name = capital(fieldIn(scope, field));
        const note = $('field-note');
        let text = `${name}: ${problem?.text}`;
        if (!problem) {
            const [lowest, highest] = limitsOf(field, field === RATE ? wanted : overlayOf(wanted, scope), this.book.limits);
            text = field.key === 'maxAmount' ? `${name}: ${field.about}`
                : `${name}: ${field.about}. ${show(field, lowest)} to ${show(field, highest)} ${field.unit}`;
        }
        if (note.title !== text) {
            note.title = text;
            note.replaceChildren(...problem ? [el('span', 'mark critical'), text]
                : [el('b', '', name), text.slice(name.length)]);
        }
    }
}

/** What we found, or else what the service said. */
const problemWith = (client, scope, field, found) =>
    found.find((each) => each.field === field && each.scope === scope)
    ?? client.refused.find((each) => each.field === field.key && (each.pair ?? GENERAL) === scope);

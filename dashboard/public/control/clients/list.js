// The clients that a search found: one row each. Rows are kept, and only what changes is written again.
import { $, el } from '../../page.js';
import { button, label, pips, write } from '../blotter.js';

export class List {
    #rows = new Map();

    /** @param on `select(client)`, `edit()`, `pull(target)` and `resume(target)`. */
    constructor(book, on) {
        Object.assign(this, { book, on, body: $('found') });
        this.body.addEventListener('keydown', (event) => this.#key(event));
    }

    draw(streamLive) {
        const { book } = this;
        const rows = book.shown.map((client) => this.#rows.get(client.id) ?? this.#build(client.id));
        if (rows.length !== this.#rows.size || rows.some((row, i) => this.body.children[i] !== row.element)) {
            this.#rows = new Map(rows.map((row) => [row.id, row]));
            this.body.replaceChildren(...rows.map((row) => row.element));
        }
        book.shown.forEach((client) => this.#drawRow(client, this.#rows.get(client.id), streamLive));
        write($('found-count'), book.matched === 0 ? `None of ${book.total} clients`
            : book.shown.length < book.matched ? `First ${book.shown.length} of ${book.matched}` : `${book.matched} of ${book.total}`);
    }

    focus() {
        this.#rows.get(this.book.selected?.id)?.name.focus();
    }

    #build(id) {
        const client = () => this.book.client(id);
        const row = { id, name: button('', 'plain', () => this.on.select(client())), mark: el('span', 'mark'), state: el('span') };
        row.pull = button('✕', 'cross', () => this.on.pull(client().target()));
        row.pull.tabIndex = -1;
        const head = el('th', '', row.name);
        head.scope = 'row';
        row.cells = ['id', 'of', 'state', 'number', 'number', 'number'].map((name) => el('td', name));
        row.cells[2].replaceChildren(row.mark, row.state);
        row.element = el('tr', '', row.cells[0], head, ...row.cells.slice(1), el('td', '', row.pull));
        row.element.addEventListener('click', (event) => {
            if (!event.target.closest('button')) {
                this.on.select(client());
                row.name.focus();
            }
        });
        row.element.addEventListener('dblclick', () => this.on.edit());
        return row;
    }

    #drawRow(client, row, streamLive) {
        const { book } = this;
        const state = book.stateOf(client, undefined, streamLive);
        const { markupTicks, skewTicks } = client.config.general;
        const signed = (ticks) => (ticks === 0 ? '–' : `${ticks > 0 ? '+' : ''}${pips(ticks)}`);
        const own = Object.keys(client.config.pairs).length;
        write(row.name, client.name);
        [client.id, book.tierLabel(client.tier), null, signed(markupTicks), signed(skewTicks), own || '–'].forEach((text, i) => {
            if (text !== null) {
                write(row.cells[i], String(text));
            }
        });
        row.mark.className = `mark ${state.level}`;
        write(row.state, state.text);
        const selected = client === book.selected;
        row.element.className = [state.id, selected ? 'selected' : '', client.staged || client.typed.size > 0 ? 'staged' : '',
            client.conflicted ? 'conflicted' : ''].filter(Boolean).join(' ');
        row.name.setAttribute('aria-current', String(selected));
        row.pull.title = `Pull ${client.name}`;
        label(row.pull, row.pull.title);
    }

    #key(event) {
        const at = event.target.closest('tr');
        if (!at || event.ctrlKey || event.metaKey || event.altKey) {
            return;
        }
        const rows = [...this.#rows.values()];
        const index = rows.findIndex(({ element }) => element === at);
        const go = (to) => {
            const row = rows[Math.min(rows.length - 1, Math.max(0, to))];
            this.on.select(this.book.client(row.id));
            row.name.focus();
        };
        const target = () => this.book.client(rows[index].id).target();
        const act = {
            ArrowUp: () => go(index - 1),
            ArrowDown: () => go(index + 1),
            PageUp: () => go(index - 10),
            PageDown: () => go(index + 10),
            Enter: event.target === rows[index].name && (() => {
                this.on.select(this.book.client(rows[index].id));
                this.on.edit();
            }),
            // A key that is held down acts once.
            p: () => event.repeat || this.on.pull(target()),
            r: () => event.repeat || this.on.resume(target()),
        }[event.key.length === 1 ? event.key.toLowerCase() : event.key];
        if (act) {
            event.preventDefault();
            act();
        }
    }
}

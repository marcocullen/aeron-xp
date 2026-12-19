// The table of prices: one row a pair, the house view first and then a cell a tier. Built once, and only what changes is
// written again.
import { $, el } from '../page.js';
import { decimal } from './fields.js';
import { digits, priceText, spreadTicks } from './price.js';

/** Writes only what is new: four times a second, 28 pairs and 4 tiers. */
export function write(element, text) {
    if (element.textContent !== text) {
        element.textContent = text;
    }
}

export function label(element, text) {
    if (element.getAttribute('aria-label') !== text) {
        element.setAttribute('aria-label', text);
    }
}

export function button(text, className, onClick) {
    const element = el('button', className, text);
    element.type = 'button';
    element.addEventListener('click', onClick);
    return element;
}

export const pips = (ticks) => decimal(ticks, 1, true);
export const signedPips = (ticks) => (ticks > 0 ? '+' : '') + pips(ticks);

/** A price with the pips large, and a bar above or below that fades when it moves up or down. */
class PriceView {
    #price = null;
    #parts = ['big', 'pips', 'tenth'].map((name) => el('span', name));
    element = el('span', 'price');

    draw(price, tickUnits) {
        if (price === this.#price) {
            return;
        }
        const before = this.#price;
        this.#price = price;
        if (price === null) {
            this.element.replaceChildren('–');
            this.element.classList.remove('up', 'down');
            return;
        }
        const { big, pips: middle, tenth } = digits(price, tickUnits);
        [big, middle, tenth].forEach((text, i) => write(this.#parts[i], text));
        if (before === null) {
            this.element.replaceChildren(...this.#parts);
            return;
        }
        this.element.classList.remove('up', 'down');
        // Two names for the same fade, or a second move in the same direction would not start it again.
        this.element.classList.toggle('again');
        this.element.classList.add(price > before ? 'up' : 'down');
    }
}

export class Blotter {
    #rows = new Map();
    #heads = new Map();

    /** @param on `select(symbol, tier)`, `edit()`, `pull(cells)` and `resume(cells)`. Tier 0 is the pair itself. */
    constructor(desk, on) {
        this.desk = desk;
        this.on = on;
        this.table = $('blotter');
        this.table.addEventListener('keydown', (event) => this.#key(event));
    }

    draw(selected, streamLive) {
        if (this.#rows.size !== this.desk.pairs.length) {
            this.#build();
        }
        for (const [tier, head] of this.#heads) {
            const cells = this.desk.pairs.map((pair) => pair.cells.find((cell) => cell.tier === tier));
            head.resume.disabled = !streamLive || this.desk.toResume(cells).length === 0;
        }
        for (const pair of this.desk.pairs) {
            this.#drawRow(pair, selected, streamLive);
        }
    }

    focus({ symbol, tier }) {
        const row = this.#rows.get(symbol);
        (tier === 0 ? row.name : row.cells.get(tier).element).focus();
    }

    #build() {
        const { desk } = this;
        const names = (...texts) => el('span', 'names', ...texts.map((text) => el('span', '', text)));
        const heads = desk.tiers.map(({ id, label: name }) => {
            const ofTier = () => desk.pairs.map((pair) => pair.cells.find((cell) => cell.tier === id));
            const pull = button('Pull', 'pull', () => this.on.pull(ofTier()));
            const resume = button('Resume', '', () => this.on.resume(ofTier()));
            pull.setAttribute('aria-label', `Pull ${name} on all pairs`);
            resume.setAttribute('aria-label', `Resume ${name} on all pairs`);
            this.#heads.set(id, { resume });
            return el('th', 'tier', el('span', 'tier-head', el('b', '', name), pull, resume), names('Bid', 'Ask', 'Spread'));
        });
        const market = el('th', 'market', el('span', 'tier-head', el('b', '', 'Market')), names('Bid', 'Ask', 'Spr'));
        const body = el('tbody');
        for (const pair of desk.pairs) {
            body.append(this.#buildRow(pair));
        }
        this.table.replaceChildren(el('thead', '', el('tr', '', el('th', 'pair', 'Pair'), market, ...heads)), body);
        this.table.querySelectorAll('thead th').forEach((th) => { th.scope = 'col'; });
    }

    #buildRow(pair) {
        const row = { cells: new Map(), market: quoteView() };
        row.symbol = el('span', 'symbol', pair.symbol);
        row.toggle = button('✕', 'toggle', () => this.#toggle(pair.cells, row.toggle));
        row.toggle.tabIndex = -1;
        row.name = el('th', 'pair', row.symbol, row.toggle);
        row.name.scope = 'row';
        row.name.tabIndex = -1;
        this.#selectable(row.name, pair, 0);
        const cells = pair.cells.map((cell) => {
            const view = quoteView();
            view.skew = el('span', 'skew');
            view.mark = el('span', 'mark');
            view.state = el('span');
            view.toggle = button('✕', 'toggle', () => this.#toggle([cell], view.toggle));
            view.toggle.tabIndex = -1;
            view.element = el('td', 'tier', el('span', 'quote', view.bid.element, view.ask.element,
                el('span', 'about', el('span', 'widths', view.skew, view.spread), el('span', 'state', view.mark, view.state)),
                view.toggle));
            view.element.tabIndex = -1;
            view.element.setAttribute('role', 'gridcell');
            this.#selectable(view.element, pair, cell.tier);
            row.cells.set(cell.tier, view);
            return view.element;
        });
        row.marketCell = el('td', 'market', el('span', 'quote', row.market.bid.element, row.market.ask.element, row.market.spread));
        row.element = el('tr', '', row.name, row.marketCell, ...cells);
        this.#rows.set(pair.symbol, row);
        return row.element;
    }

    #selectable(element, pair, tier) {
        element.addEventListener('focus', () => this.on.select(pair.symbol, tier));
        element.addEventListener('dblclick', () => this.on.edit());
    }

    /** What the button says is what it does, even if the cells change under the finger. */
    #toggle(cells, toggle) {
        // Back to the cell, where the keys work.
        toggle.closest('td, th').focus();
        this.on[toggle.dataset.does](cells);
    }

    #drawRow(pair, selected, streamLive) {
        const row = this.#rows.get(pair.symbol);
        const isPair = pair.symbol === selected.symbol;
        row.element.classList.toggle('selected', isPair);
        row.name.tabIndex = isPair && selected.tier === 0 ? 0 : -1;
        row.name.classList.toggle('current', isPair && selected.tier === 0);
        this.#drawToggle(row.toggle, pair.cells, `${pair.symbol} on all tiers`, streamLive);

        const market = pair.market?.quote?.[0] ?? null;
        drawQuote(row.market, market, pair.tickUnits);
        row.marketCell.classList.toggle('old', this.desk.isMarketOld(pair, streamLive));

        for (const cell of pair.cells) {
            const view = row.cells.get(cell.tier);
            const state = this.desk.stateOf(cell, streamLive);
            const quote = cell.quote?.[0] ?? null;
            const skew = cell.config.skewTicks;
            const current = isPair && selected.tier === cell.tier;
            drawQuote(view, quote, pair.tickUnits);
            write(view.skew, skew === 0 ? '' : `${skew > 0 ? '↑' : '↓'}${pips(Math.abs(skew))}`);
            write(view.state, state.text);
            view.mark.className = `mark ${state.level}`;
            view.element.className = ['tier', state.id, current ? 'current' : '', cell.staged || cell.typed.size > 0 ? 'staged' : '',
                cell.conflicted ? 'conflicted' : '', this.desk.isOld(cell, streamLive) ? 'old' : ''].filter(Boolean).join(' ');
            view.element.tabIndex = current ? 0 : -1;
            const name = `${pair.symbol} ${this.desk.tierLabel(cell.tier)}`;
            label(view.element, [name, state.text, ...quote ? [`bid ${priceText(quote[0], pair.tickUnits)}`,
                `ask ${priceText(quote[1], pair.tickUnits)}`, `spread ${pips(spreadTicks(quote, pair.tickUnits))} pips`] : [],
            ...skew ? [`skew ${signedPips(skew)} pips`] : [], ...cell.staged ? ['changes staged'] : []].join(', '));
            this.#drawToggle(view.toggle, [cell], name, streamLive);
        }
    }

    #drawToggle(toggle, cells, name, streamLive) {
        const anyOn = cells.some((cell) => cell.config.enabled);
        const does = anyOn ? 'pull' : 'resume';
        toggle.dataset.does = does;
        toggle.disabled = !anyOn && (!streamLive || this.desk.toResume(cells).length === 0);
        write(toggle, anyOn ? '✕' : '▶');
        label(toggle, `${anyOn ? 'Pull' : 'Resume'} ${name}`);
        toggle.title = toggle.getAttribute('aria-label');
    }

    #key(event) {
        const at = event.target.closest('th.pair[tabindex], td.tier');
        if (!at || event.target !== at || event.ctrlKey || event.metaKey || event.altKey) {
            return;
        }
        const rows = [...this.#rows.values()];
        const row = rows.findIndex(({ element }) => element.contains(at));
        const stops = (each) => [each.name, ...[...each.cells.values()].map((view) => view.element)];
        const column = stops(rows[row]).indexOf(at);
        const go = (toRow, toColumn) => stops(rows[Math.min(rows.length - 1, Math.max(0, toRow))])
            .at(Math.min(this.desk.tiers.length, Math.max(0, toColumn))).focus();
        const act = {
            ArrowUp: () => go(row - 1, column),
            ArrowDown: () => go(row + 1, column),
            ArrowLeft: () => go(row, column - 1),
            ArrowRight: () => go(row, column + 1),
            PageUp: () => go(row - 10, column),
            PageDown: () => go(row + 10, column),
            Home: () => go(row, 0),
            End: () => go(row, this.desk.tiers.length),
            Enter: () => this.on.edit(),
            p: () => this.#ofStop(row, column, 'pull', event),
            r: () => this.#ofStop(row, column, 'resume', event),
        }[event.key.length === 1 ? event.key.toLowerCase() : event.key];
        if (act) {
            event.preventDefault();
            act();
        }
    }

    #ofStop(row, column, does, event) {
        // A key that is held down acts once.
        if (!event.repeat) {
            const { cells } = this.desk.pairs[row];
            this.on[does](column === 0 ? cells : [cells[column - 1]]);
        }
    }
}

const quoteView = () => ({ bid: new PriceView(), ask: new PriceView(), spread: el('span', 'spread') });

function drawQuote(view, quote, tickUnits) {
    view.bid.draw(quote?.[0] ?? null, tickUnits);
    view.ask.draw(quote?.[1] ?? null, tickUnits);
    write(view.spread, quote ? pips(spreadTicks(quote, tickUnits)) : '–');
}

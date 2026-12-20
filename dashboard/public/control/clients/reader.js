// Reads clients from the service into the book: what is searched for, and everything on the page when somebody has changed something.
// No DOM here, so it can be tested.

/** As many as the service gives in one answer. */
export const MOST_IDS = 50;

export class Reader {
    /** The last read failed, so what is shown may be old. */
    unreachable = false;
    /** Which answer belongs to the newest search. */
    #searches = 0;
    #text = '';
    /** The newest change that everything on the page has been read after. */
    #seenRevision = null;
    #refreshing = false;

    /** @param load gives the answer to a query such as `{ find: 'gold' }`, and throws if there is none */
    constructor(book, load) {
        Object.assign(this, { book, load });
    }

    byIds(clients) {
        return this.load({ ids: [...new Set(clients.map(({ id }) => id))].slice(0, MOST_IDS).join() });
    }

    /** @param id the client to select if none is yet */
    async search(text = this.#text, id = 0) {
        this.#text = text;
        const number = ++this.#searches;
        await this.#try(async () => {
            const found = await this.load({ find: text });
            if (number === this.#searches) {
                this.book.ingest(found, true);
                if (this.book.selected === null) {
                    await this.#select(id);
                }
            }
        });
    }

    /** Selects this client, or else the first one found. */
    select(id) {
        return this.#try(() => this.#select(id));
    }

    async #select(id) {
        const { book } = this;
        if (Number.isSafeInteger(id) && id > 0 && !book.client(id)) {
            book.ingest(await this.byIds([{ id }]));
        }
        book.selected = book.client(id) ?? book.shown[0] ?? null;
    }

    /**
     * For each event. Reads all that we show or wait for again if something has changed, or if we could not read last time. Nothing
     * else would end that. One at a time.
     */
    async refresh(revision, id = 0) {
        if (this.#refreshing || (revision === this.#seenRevision && !this.unreachable)) {
            return;
        }
        this.#refreshing = true;
        await this.search(this.#text, id);
        if (!this.unreachable) {
            await this.#try(async () => {
                const others = this.book.others();
                for (let i = 0; i < others.length; i += MOST_IDS) {
                    this.book.ingest(await this.byIds(others.slice(i, i + MOST_IDS)));
                }
            });
        }
        if (!this.unreachable) {
            this.#seenRevision = revision;
        }
        this.#refreshing = false;
    }

    async #try(read) {
        try {
            await read();
            this.unreachable = false;
        } catch {
            this.unreachable = true;
        }
    }
}

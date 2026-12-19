/** Long enough for a slow service, because a send is not tried again. */
const ANSWER_MILLIS = 10_000;
/** A pull asks again instead of waiting. The revision makes that safe: a late one is refused if the cell has changed since. */
const PULL_ANSWER_MILLIS = 1000;
const KEEP_TRYING_MILLIS = 10_000;
const RETRY_MILLIS = 250;

const pause = (millis) => new Promise((resolve) => { setTimeout(resolve, millis); });

/**
 * Sends changes and tells the desk how it went. A pull does not give up at the first trouble: whatever else the cell was set to
 * in the meantime, off is still what is wanted, and asking twice does no harm. Anything else is tried once and left to the trader.
 */
export class Sender {
    /**
     * @param post   sends a body to `/changes`, waits so many milliseconds, and gives `{ status, body }`. Throws if there was no
     *               answer
     * @param latest gives the newest message
     */
    constructor(desk, post, latest, { now = Date.now, sleep = pause } = {}) {
        Object.assign(this, { desk, post, latest, now, sleep });
    }

    /** Everything staged, as one request. */
    async send() {
        if (this.desk.whyNotSend() !== null) {
            return;
        }
        const cells = this.desk.stagedCells();
        const changes = cells.map((cell) => ({ cell, config: cell.wanted }));
        this.desk.sending = true;
        try {
            await this.#once(this.desk.begin('send', cells), changes);
        } finally {
            this.desk.sending = false;
        }
    }

    /**
     * @param asked the cells, with the configuration the trader saw. Any that has changed since is left alone
     * @return how many were asked for
     */
    async resume(asked) {
        const off = this.desk.toResume(asked.filter(({ cell, config }) => cell.config.revision === config.revision)
            .map(({ cell }) => cell));
        if (off.length > 0) {
            await this.#once(this.desk.begin('resume', off), switched(off, true));
        }
        return off.length;
    }

    async pull(cells, streamLive = true) {
        const on = this.desk.toPull(cells, streamLive);
        if (on.length === 0) {
            return;
        }
        const entry = this.desk.begin('pull', on);
        const giveUpAt = this.now() + KEEP_TRYING_MILLIS;
        while (true) {
            // Read again each time: someone may have changed them.
            const changes = switched(on, false);
            const answer = await this.#ask(changes, PULL_ANSWER_MILLIS);
            if (answer.status === 200) {
                this.desk.accepted(entry, changes, answer.body.revision);
                return;
            }
            const worthAnother = answer.status === 409 || answer.status === null || answer.status >= 500;
            if (!worthAnother || this.now() >= giveUpAt) {
                this.#refuse(entry, answer);
                return;
            }
            entry.text = answer.status === 409 ? 'Changed meanwhile, trying again' : 'No answer, trying again';
            await this.sleep(RETRY_MILLIS);
            // An answer that came too late may have been a yes.
            if (await this.#catchUp() && on.every((cell) => !cell.config.enabled && cell.inFlight === 1)) {
                this.desk.accepted(entry, switched(on, false), Math.max(...on.map((cell) => cell.config.revision)));
                return;
            }
        }
    }

    async #once(entry, changes) {
        const answer = await this.#ask(changes, ANSWER_MILLIS);
        if (answer.status === 200) {
            this.desk.accepted(entry, changes, answer.body.revision);
            return;
        }
        if (answer.status === 409) {
            await this.#seeConflicts(answer.body.conflicts);
        }
        this.#refuse(entry, answer);
    }

    /** Gives `{ status, body }`, with null for no answer, or none that makes sense. */
    async #ask(changes, answerMillis) {
        const body = {
            changes: changes.map(({ cell, config }) => {
                const { revision, ...values } = config;
                return { pair: cell.pair.symbol, tier: cell.tier, basedOnRevision: revision, config: values };
            }),
        };
        try {
            const answer = await this.post(body, answerMillis);
            const understood = answer.status !== 200 || Number.isSafeInteger(answer.body?.revision);
            return understood ? { status: answer.status, body: answer.body ?? {} } : { status: null, body: {} };
        } catch {
            return { status: null, body: {} };
        }
    }

    #refuse(entry, { status, body }) {
        const problems = body.problems ?? [];
        for (const { pair, tier, field, text } of problems) {
            this.desk.cell(pair, tier)?.refused.push({ field, text });
        }
        const said = problems.map(({ pair, tier, field, text }) =>
            [pair, tier === null ? null : this.desk.tierLabel(tier), field].filter(Boolean).concat(text).join(' ')).join('. ');
        const conflicts = body.conflicts?.length ?? 0;
        let text = `Refused (${status}). ${said}`.trim();
        if (status === null || (status >= 500 && problems.length === 0)) {
            text = 'No answer from the control service, so it may or may not have been taken';
        } else if (status === 409) {
            text = `${conflicts === 1 ? 'A cell was' : `${conflicts} cells were`} changed by someone else first. `
                + 'None of it was taken';
        }
        this.desk.failed(entry, text);
    }

    /** The stream brings what they changed within a quarter of a second. Ask, so as not to depend on it. */
    async #seeConflicts(conflicts = []) {
        const unseen = () => conflicts.some(({ pair, tier, revision }) => this.desk.cell(pair, tier)?.config.revision < revision);
        for (let i = 0; i < 4 && unseen(); i++) {
            await this.#catchUp();
            if (unseen()) {
                await this.sleep(RETRY_MILLIS);
            }
        }
    }

    /** Returns false if there was no message to be had. */
    async #catchUp() {
        try {
            const message = await this.latest();
            if (message.time > this.desk.time) {
                this.desk.ingest(message);
            }
            return true;
        } catch {
            // Then the stream will have to bring it.
            return false;
        }
    }
}

const switched = (cells, enabled) => cells.map((cell) => ({ cell, config: { ...cell.config, enabled } }));

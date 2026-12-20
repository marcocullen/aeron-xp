/** Long enough for a slow service, because a send is not tried again. */
const ANSWER_MILLIS = 10_000;
/** A pull asks again instead of waiting. The revision makes that safe: a late one is refused if the cell has changed since. */
const PULL_ANSWER_MILLIS = 1000;
const KEEP_TRYING_MILLIS = 10_000;
const RETRY_MILLIS = 250;

const pause = (millis) => new Promise((resolve) => { setTimeout(resolve, millis); });

/** Sends a body as JSON, for the sender. */
export const postTo = (url) => async (body, answerMillis) => {
    const response = await fetch(url, {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
        signal: AbortSignal.timeout(answerMillis),
    });
    // A page from a proxy or an empty answer is not JSON. The status still counts.
    return { status: response.status, body: await response.json().catch(() => null) };
};

/**
 * Sends changes and tells the desk how it went. A pull does not give up at the first trouble: whatever else the cell was set to
 * in the meantime, off is still what is wanted, and asking twice does no harm. Anything else is tried once and left to the trader.
 */
export class Sender {
    /**
     * @param desk   what is edited: a `Desk`, or the `Book` of clients
     * @param post   sends a body with changes, waits so many milliseconds, and gives `{ status, body }`. Throws if there was no
     *               answer
     * @param latest gives the newest message about these cells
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
            await this.#once(this.desk.begin('resume', off), this.#switched(off, true));
        }
        return off.length;
    }

    /** All of them are sent, also those that look off: only the service knows, and what we have may be old. */
    async pull(cells) {
        if (cells.length === 0) {
            return;
        }
        const entry = this.desk.begin('pull', cells);
        const giveUpAt = this.now() + KEEP_TRYING_MILLIS;
        while (true) {
            // Read again each time: someone may have changed them.
            const changes = this.#switched(cells, false);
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
            // An answer that came too late may have been a yes. What we read may be older than our request, so it only counts for
            // cells that have changed since, and not if it lacks what we were in conflict with.
            if (await this.#catchUp(cells) && !this.#lacks(answer.body.conflicts) && changes.every(({ cell, config }) =>
                this.desk.isOff(cell) && cell.inFlight === 1 && cell.config.revision > config.revision)) {
                this.desk.foundOff(entry);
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
            await this.#seeConflicts(entry.cells, answer.body.conflicts);
        }
        this.#refuse(entry, answer);
    }

    /** Gives `{ status, body }`, with null for no answer, or none that makes sense. */
    async #ask(changes, answerMillis) {
        const body = { changes: changes.map((each) => this.desk.toChange(each)) };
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
        for (const problem of problems) {
            this.desk.find(problem)?.refused.push(problem);
        }
        const said = problems.map((problem) => [...this.desk.whatIs(problem), problem.text].join(' ')).join('. ');
        const { noun } = this.desk;
        const conflicts = body.conflicts?.length ?? 0;
        let text = `Refused (${status}). ${said}`.trim();
        if (status === null || (status >= 500 && problems.length === 0)) {
            text = 'No answer from the control service, so it may or may not have been taken';
        } else if (status === 409) {
            text = `${conflicts === 1 ? `A ${noun} was` : `${conflicts} ${noun}s were`} changed by someone else first. `
                + 'None of it was taken';
        }
        this.desk.failed(entry, text);
    }

    /** The stream brings what they changed within a quarter of a second. Ask, so as not to depend on it. */
    async #seeConflicts(cells, conflicts) {
        for (let i = 0; i < 4 && this.#lacks(conflicts); i++) {
            await this.#catchUp(cells);
            if (this.#lacks(conflicts)) {
                await this.sleep(RETRY_MILLIS);
            }
        }
    }

    /** Whether the desk has not seen these changes yet. */
    #lacks(conflicts = []) {
        return conflicts.some((each) => this.desk.find(each)?.config.revision < each.revision);
    }

    /** Returns false if there was no message to be had. */
    async #catchUp(cells) {
        try {
            this.desk.catchUp(await this.latest(cells));
            return true;
        } catch {
            // Then the stream will have to bring it.
            return false;
        }
    }

    #switched(cells, enabled) {
        return cells.map((cell) => ({ cell, config: this.desk.switched(cell, enabled) }));
    }
}

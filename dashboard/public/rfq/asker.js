// Asking once or again and again, and which answer is the one to show. No DOM here.
import { outcomeOf } from './answer.js';

const INTERVAL_MILLIS = 250;
/** When nobody can answer anyway. */
const SLOW_INTERVAL_MILLIS = 1000;
/** The gateway itself gives up after half a second. */
const GIVE_UP_MILLIS = 3000;
/** Some 5 minutes at 4 a second. */
const MOST_POINTS = 1200;

/**
 * Posts a question, and says what came of it and how long that took. It never throws.
 *
 * @param now in milliseconds, with the finest clock there is
 */
export const postTo = (url, now = () => performance.now(), doFetch = fetch) => async (request, signal) => {
    const start = now();
    try {
        const response = await doFetch(url, {
            method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(request),
            signal: AbortSignal.any([signal, AbortSignal.timeout(GIVE_UP_MILLIS)]),
        });
        const text = await response.text();
        // The last byte is here. What follows is our own time.
        const received = now();
        let body = null;
        try {
            body = JSON.parse(text);
        } catch {
            // Not from our gateway. The status says what can be said.
        }
        return { status: response.status, body, wholeNanos: (received - start) * 1e6, receivedMillis: received };
    } catch (error) {
        return { failed: error.name === 'TimeoutError' ? 'timeout' : 'unreachable', wholeNanos: (now() - start) * 1e6, receivedMillis: now() };
    }
};

export class Asker {
    /** The newest answer: `{ question, outcome, wholeNanos, receivedMillis }`. Null before the first. */
    shown = null;
    /** The question that is out, or null. */
    waiting = null;
    /** For the drawing: `{ time, wholeNanos, aeronNanos }`, with `aeronNanos` null if no instance answered. */
    history = [];
    keeping = false;
    #number = 0;
    #abort = null;
    #timer = null;
    #next = null;

    /**
     * @param post    `(request, signal)`, as from `postTo`
     * @param changed called after each change
     */
    constructor(post, changed, { later = (act, millis) => setTimeout(act, millis), cancel = (timer) => clearTimeout(timer), time = Date.now } = {}) {
        Object.assign(this, { post, changed, later, cancel, time });
    }

    /**
     * Asks now. A question that is still out does not count any more: whatever comes back for it, also if it comes later than the
     * answer to this one, is dropped.
     *
     * @param question `{ request, ... }`. It is kept with its answer, so that the two are always shown together
     */
    async ask(question) {
        this.cancel(this.#timer);
        this.#abort?.abort();
        const abort = new AbortController();
        this.#abort = abort;
        const number = ++this.#number;
        this.waiting = question;
        this.changed();
        const reply = await this.post(question.request, abort.signal);
        if (number !== this.#number) {
            return;
        }
        const outcome = outcomeOf(reply);
        this.waiting = null;
        this.shown = { question, outcome, wholeNanos: reply.wholeNanos, receivedMillis: reply.receivedMillis };
        this.history.push({
            time: this.time(), wholeNanos: reply.wholeNanos, aeronNanos: outcome.answer?.roundTripNanos ?? null,
        });
        this.history.splice(0, this.history.length - MOST_POINTS);
        if (this.keeping) {
            const pause = outcome.answer ? INTERVAL_MILLIS : SLOW_INTERVAL_MILLIS;
            this.#timer = this.later(() => this.#again(), Math.max(0, pause - reply.wholeNanos / 1e6));
        }
        this.changed();
    }

    /**
     * Asks a few times a second, one question at a time, until `stop`.
     *
     * @param next gives the question as the form has it then, or null if it cannot be asked as it is. Then we look again later
     */
    keep(next) {
        this.#next = next;
        this.keeping = true;
        this.history = [];
        this.#again();
    }

    stop() {
        this.keeping = false;
        this.cancel(this.#timer);
        this.changed();
    }

    #again() {
        if (!this.keeping) {
            return;
        }
        const question = this.#next();
        if (question) {
            this.ask(question);
        } else {
            this.#timer = this.later(() => this.#again(), INTERVAL_MILLIS);
            this.changed();
        }
    }
}

/** The drawing in numbers, also for whoever cannot see it. Null before there is anything. */
export function summary(history) {
    if (history.length === 0) {
        return null;
    }
    const of = (values) => {
        const sorted = values.filter((each) => each !== null).sort((one, other) => one - other);
        return sorted.length === 0 ? null : { middle: sorted[Math.floor((sorted.length - 1) / 2)], slowest: sorted.at(-1) };
    };
    const answered = history.filter(({ aeronNanos }) => aeronNanos !== null);
    return {
        asked: history.length, unanswered: history.length - answered.length,
        whole: of(answered.map(({ wholeNanos }) => wholeNanos)), aeron: of(answered.map(({ aeronNanos }) => aeronNanos)),
    };
}

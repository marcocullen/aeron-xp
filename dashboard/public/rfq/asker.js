// Asking once or again and again, and which answer is the one to show. No DOM here.
import { outcomeOf } from './answer.js';

const INTERVAL_MILLIS = 250;
/** When nobody can answer anyway. */
const SLOW_INTERVAL_MILLIS = 1000;
/** The gateway itself gives up after half a second. */
const GIVE_UP_MILLIS = 3000;
/** Some 5 minutes at 4 a second. */
const MOST_POINTS = 1200;

/** Before this nobody needs to be told that we are waiting. */
const PATIENCE_MILLIS = 300;

/**
 * A moment, by both clocks there are. The fine one may stand still while the machine sleeps, and the other one may be set. Neither
 * is right alone.
 */
export const instant = () => ({ fine: performance.now(), wall: Date.now() });

/** The longest it can have been, in milliseconds. */
export const elapsed = (from, to) => Math.max(0, to.fine - from.fine, to.wall - from.wall);

/**
 * Posts a question, and says what came of it and how long that took. It never throws.
 *
 * @param now in milliseconds, with the finest clock there is
 */
export const postTo = (url, now = () => performance.now(), doFetch = fetch) => async (request) => {
    const start = now();
    try {
        const response = await doFetch(url, {
            method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(request),
            signal: AbortSignal.timeout(GIVE_UP_MILLIS),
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
        return { status: response.status, body, wholeNanos: (received - start) * 1e6 };
    } catch (error) {
        return { failed: error.name === 'TimeoutError' ? 'timeout' : 'unreachable', wholeNanos: (now() - start) * 1e6 };
    }
};

export class Asker {
    /** The newest answer: `{ number, question, outcome, wholeNanos, asked, received }`, the last two as from `instant`. Null before the first. */
    shown = null;
    /** The newest question, as `{ question, asked }`, until it is answered. */
    waiting = null;
    /** For the drawing: `{ time, wholeNanos, aeronNanos }`, with `aeronNanos` null if no instance answered. */
    history = [];
    keeping = false;
    #paused = false;
    #number = 0;
    #timer = null;
    #next = null;

    /**
     * @param post    as from `postTo`
     * @param changed called after each change
     */
    constructor(post, changed, { later = (act, millis) => setTimeout(act, millis), cancel = (timer) => clearTimeout(timer), now = instant } = {}) {
        Object.assign(this, { post, changed, later, cancel, now });
    }

    /**
     * Asks now. What comes back is shown unless the answer to a newer question already is. So slow answers are seen too, and one that
     * was overtaken never replaces a newer one.
     *
     * @param question `{ request, ... }`. It is kept with its answer, so that the two are always shown together
     */
    async ask(question) {
        this.cancel(this.#timer);
        const number = ++this.#number;
        const asked = this.now();
        this.waiting = { question, asked };
        this.changed();
        const reply = await this.post(question.request);
        if (number < this.shown?.number) {
            return;
        }
        const outcome = outcomeOf(reply);
        const received = this.now();
        this.shown = { number, question, outcome, wholeNanos: reply.wholeNanos, asked, received };
        this.history.push({
            time: received.wall, wholeNanos: reply.wholeNanos, aeronNanos: outcome.answer?.roundTripNanos ?? null,
        });
        this.history.splice(0, this.history.length - MOST_POINTS);
        if (number === this.#number) {
            this.waiting = null;
            const pause = outcome.answer ? INTERVAL_MILLIS : SLOW_INTERVAL_MILLIS;
            this.#againIn(Math.max(0, pause - reply.wholeNanos / 1e6));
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

    /**
     * Nobody looks, so nobody needs a price: asking again and again stops, and goes on when somebody looks again. It would use up the
     * client's allowance and keep the gateway awake.
     */
    pause(paused) {
        this.#paused = paused;
        this.cancel(this.#timer);
        // With one still out, its answer goes on.
        if (!paused && !this.waiting) {
            this.#again();
        }
    }

    /**
     * Whether to say that we are waiting instead of showing the last answer. Not while we keep asking: the last answer stays until the
     * next one is there, and its age says how old it is. Nor once there is an answer that came after the question.
     */
    isLate() {
        return this.waiting !== null && !(this.keeping && this.shown) && elapsed(this.waiting.asked, this.now()) > PATIENCE_MILLIS
            && !(this.shown?.received.fine >= this.waiting.asked.fine);
    }

    #againIn(millis) {
        if (this.keeping && !this.#paused) {
            this.#timer = this.later(() => this.#again(), millis);
        }
    }

    #again() {
        if (!this.keeping || this.#paused) {
            return;
        }
        const question = this.#next();
        if (question) {
            this.ask(question);
        } else {
            this.#againIn(INTERVAL_MILLIS);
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

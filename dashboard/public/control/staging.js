// What the control panel and the clients' page have in common: edits that wait to be sent, and what became of those that were.

const MAX_LOG = 20;

/**
 * A subclass has `cells()`, the things that can be edited, and `problems()`, what is wrong with the edits. Each cell has `staged`,
 * which is null without edits, `conflicted`, and `inFlight`, the requests on their way that change it.
 */
export class Staging {
    /** What was sent, newest first. */
    log = [];
    /** The staged edits are on their way, and cannot be changed until we know the answer. */
    sending = false;
    /** Numbers what is sent, in the order in which the trader asked for it. Answers come in any order. */
    #asked = 0;

    constructor(now = Date.now) {
        this.now = now;
    }

    stagedCells() {
        return this.cells().filter((cell) => cell.staged);
    }

    conflicts() {
        return this.cells().filter((cell) => cell.conflicted);
    }

    /** Why the staged edits cannot go now, in a word or two, or null. */
    whyNotSend(streamLive = true) {
        if (this.sending) {
            return 'Sending';
        }
        if (!streamLive) {
            return 'Not live';
        }
        if (this.conflicts().length > 0) {
            return 'Conflict';
        }
        if (this.problems().length > 0) {
            return 'Not valid';
        }
        return this.stagedCells().length === 0 ? 'Nothing staged' : null;
    }

    /** A line in the log, and the cells marked as on their way. */
    open(kind, cells) {
        const entry = { number: ++this.#asked, kind, cells, at: this.now(), state: 'sending', text: '', waiting: new Map() };
        this.log = [entry, ...this.log].slice(0, MAX_LOG);
        cells.forEach((cell) => { cell.inFlight++; });
        return entry;
    }

    /** The service has it. Now each cell waits until its revision is in use. */
    taken(entry, revisionOf) {
        entry.state = 'pending';
        entry.cells.forEach((cell) => { entry.waiting.set(cell, revisionOf(cell)); });
    }

    /** @param inUse whether a cell's revision is */
    settleLog(inUse) {
        for (const entry of this.log.filter((each) => each.state === 'pending')) {
            for (const [cell, revision] of entry.waiting) {
                if (inUse(cell, revision)) {
                    entry.waiting.delete(cell);
                }
            }
            if (entry.waiting.size === 0) {
                Object.assign(entry, { state: 'live', tookMillis: this.now() - entry.at });
            }
        }
    }
}

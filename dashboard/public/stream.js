const QUIET_MILLIS = 3500;
const GIVE_UP_MILLIS = 10_000;
const RETRY_MILLIS = 2000;

/**
 * Keeps a server-sent event stream open. The browser retries by itself when the connection drops, but not after an error
 * status, and it cannot tell when a stream is open and says nothing. So this reopens it in both cases.
 */
export class Stream {
    state = 'connecting';
    lastMessageAt = null;
    #source = null;
    #openedAt = 0;

    /**
     * @param onMessage   may return false for a message it has had already
     * @param quietMillis how long without a message before we call it stalled. Several times what is normal
     */
    constructor(url, onMessage, onState, quietMillis = QUIET_MILLIS) {
        this.url = url;
        this.quietMillis = quietMillis;
        this.onMessage = onMessage;
        this.onState = onState;
        this.#open();
        setInterval(() => this.#check(), 500);
    }

    #open() {
        this.#source?.close();
        this.#openedAt = Date.now();
        const source = new EventSource(this.url);
        this.#source = source;
        source.onmessage = (event) => {
            let message;
            try {
                message = JSON.parse(event.data);
            } catch (error) {
                console.error('Unreadable message', error);
                return;
            }
            // One that says nothing new, or that nobody could read, is no sign of life.
            if (this.onMessage(message) !== false) {
                this.lastMessageAt = Date.now();
                this.state = 'live';
            }
        };
        source.onerror = () => {
            this.state = this.lastMessageAt === null ? 'connecting' : 'disconnected';
            this.onState();
        };
    }

    #check() {
        const now = Date.now();
        const quietFor = now - Math.max(this.lastMessageAt ?? 0, this.#openedAt);
        if (this.state === 'live' && quietFor > this.quietMillis) {
            this.state = 'stalled';
        }
        const closed = this.#source.readyState === EventSource.CLOSED && now - this.#openedAt > RETRY_MILLIS;
        if (closed || quietFor > GIVE_UP_MILLIS) {
            this.#open();
        }
        this.onState();
    }
}

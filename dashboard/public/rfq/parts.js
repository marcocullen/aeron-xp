// Where the time went: the round trip of one question, and the way of one price. No DOM here.
import { duration } from '../format.js';

/**
 * The round trip in parts that add up to the whole.
 *
 * @param wholeNanos that the page measured
 * @param answer     with `gatewayNanos`, and if an instance answered also `roundTripNanos` and `serviceNanos`, which are parts of it
 */
export function roundTrip(wholeNanos, { gatewayNanos, roundTripNanos = null, serviceNanos = null, attempts }) {
    // A browser's clock is made coarse on purpose, so a part could come out below nothing.
    const browser = Math.max(0, wholeNanos - gatewayNanos);
    const parts = [{ id: 'browser', label: 'Browser to gateway and back', nanos: browser, about: 'HTTP, and this page' }];
    if (roundTripNanos === null) {
        parts.push({ id: 'gateway', label: 'In the gateway, waiting', nanos: gatewayNanos, about: 'for an instance that says something' });
    } else {
        parts.push(
            { id: 'gateway', label: 'In the gateway', nanos: gatewayNanos - roundTripNanos,
                about: attempts > 1 ? 'most of it waiting for the instance asked first' : 'JSON, and from thread to thread' },
            { id: 'aeron', label: 'Gateway to service and back', nanos: roundTripNanos - serviceNanos, about: 'over Aeron' },
            { id: 'service', label: 'Inside the service', nanos: serviceNanos, about: 'finding the matches' });
    }
    return { whole: browser + gatewayNanos, browser, parts };
}

/** The sentence that keeps anyone from taking the browser's time for the service's. */
export function roundTripInWords({ whole, browser, parts }) {
    const aeron = parts.find(({ id }) => id === 'aeron');
    if (!aeron) {
        return 'Nobody answered, so this is only how long we waited.';
    }
    const system = aeron.nanos + parts.find(({ id }) => id === 'service').nanos;
    const asked = `A program that asks over Aeron waits ${duration(system)}.`;
    const largest = parts.reduce((one, other) => (other.nanos > one.nanos ? other : one));
    return largest.id === 'browser'
        ? `The browser takes ${percent(browser / whole)} of it, ${browser > whole / 2 ? 'by far ' : ''}the largest part. ${asked}`
        : `This time the largest part is not the browser's: ${percent(largest.nanos / whole)} went by ${largest.label.charAt(0).toLowerCase()}${
            largest.label.slice(1)}. ${asked}`;
}

export const percent = (share) => (share > 0.99 && share < 1 ? 'over 99%' : share > 0 && share < 0.01 ? 'under 1%' : `${Math.round(share * 100)}%`);

/** In the order in which a price goes through them. A wait is chosen, not slow. The table in docs/RFQ.md has them too. */
const JOURNEY = [
    ['marketToEngineNanos', 'Market to engine', 'the vendor sends a tick, the feed handler reads it'],
    ['pricingNanos', 'Pricing', 'cleanse, aggregate, price and send'],
    ['throttleNanos', 'Held by the throttle', 'the tier gets a price only so often', true],
    ['toServiceNanos', 'To the service', 'the engine sends, the service stores'],
    ['shelfNanos', 'On the shelf', 'in the service, until you asked', true],
    ['answeringNanos', 'Answering', 'finding the matches'],
    ['flightNanos', 'Flight', 'the service sends, the gateway has it'],
];

/**
 * The way of one price from the vendor to us.
 *
 * @param journey of a match, or null if the clocks do not compare
 * @return null, or `{ whole, waits, flight, parts }`. `flight` is the whole without the waits: what the system itself costs
 */
export function journeyOf(journey) {
    if (!journey) {
        return null;
    }
    const parts = JOURNEY.map(([key, label, about, wait = false]) => ({ id: key, label, about, wait, nanos: journey[key] }));
    const sum = (some) => some.reduce((total, { nanos }) => total + nanos, 0);
    const waits = sum(parts.filter(({ wait }) => wait));
    const whole = sum(parts);
    return { whole, waits, flight: whole - waits, parts };
}

/** For drawing to scale: how wide each is, in percent. A part below nothing takes no room. */
export function shares(parts) {
    const total = parts.reduce((sum, { nanos }) => sum + Math.max(0, nanos), 0);
    return parts.map(({ nanos }) => (total === 0 ? 0 : (Math.max(0, nanos) / total) * 100));
}

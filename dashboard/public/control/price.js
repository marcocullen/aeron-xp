// What a price is (docs/CONTROL.md, section 4), and how one is written. Whole numbers only, in units of 1e-8.

/**
 * One band as a tier would see it: `[bid, ask]`, or null for no price. The pricer starts from the book and we start from the
 * house view, which is the book rounded out to a tick. So with an odd book this can be a tick away from the real one.
 */
export function priceBand(market, band, config, volume, tickUnits) {
    if (!market || market[0] > market[1] || volume > config.maxVolume) {
        return null;
    }
    const [bid, ask] = market;
    // Both doubled, so that the half way point of an odd spread is still a whole number.
    const mid = bid + ask + 2 * config.skewTicks * tickUnits;
    const half = Math.max(ask - bid + 2 * config.markupTicks[band] * tickUnits, config.minSpreadTicks * tickUnits);
    if (half > config.maxSpreadTicks * tickUnits) {
        return null;
    }
    const ourBid = Math.floor((mid - half) / (2 * tickUnits)) * tickUnits;
    const ourAsk = Math.ceil((mid + half) / (2 * tickUnits)) * tickUnits;
    return ourBid > 0 ? [ourBid, ourAsk] : null;
}

/** Every band. An array of nulls when the tier is off or there is no market. */
export function priceOf(market, config, bandVolumes, tickUnits) {
    return bandVolumes.map((volume, band) => (config.enabled
        ? priceBand(market?.[band], band, config, volume, tickUnits) : null));
}

/** Split the way dealers read it: 1.08499 is 1.08, then the pips 49, then the tenth 9. */
export function digits(price, tickUnits) {
    const decimals = 8 - Math.round(Math.log10(tickUnits));
    const text = String(Math.round(price / tickUnits)).padStart(decimals + 1, '0');
    const whole = `${text.slice(0, -decimals)}.${text.slice(-decimals)}`;
    return { big: whole.slice(0, -3), pips: whole.slice(-3, -1), tenth: whole.slice(-1) };
}

export function priceText(price, tickUnits) {
    const { big, pips, tenth } = digits(price, tickUnits);
    return big + pips + tenth;
}

export const spreadTicks = (quote, tickUnits) => Math.round((quote[1] - quote[0]) / tickUnits);

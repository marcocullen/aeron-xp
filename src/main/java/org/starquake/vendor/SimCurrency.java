package org.starquake.vendor;

/**
 * A currency and what one unit is worth at the start, in units of 1e-10 dollars. The yen counts per hundred, so that
 * all values are of the same size and every pair has five decimals: 150.000 yen to the dollar is 1.50000 hundreds.
 */
enum SimCurrency {
    USD(10_000_000_000L),
    EUR(10_850_000_000L),
    GBP(12_700_000_000L),
    JPY(6_666_666_667L),
    CHF(11_300_000_000L),
    AUD(6_600_000_000L),
    CAD(7_300_000_000L),
    NZD(6_050_000_000L);

    final long openingValue;

    SimCurrency(long openingValue) {
        this.openingValue = openingValue;
    }
}

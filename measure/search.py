"""Looks for the highest rate that holds for a whole minute. What a run is, the caller knows."""
import verdict

#: The most for one rate. One stall that has nothing to do with the rate must not settle it.
ATTEMPTS = 3
#: Less than this a second is not worth looking for.
LOWEST = 500


def lower(rate, stride):
    """None if there is nothing lower to try."""
    return max(LOWEST, verdict.rounded(rate * (1 - stride))) if rate > LOWEST else None


def highest_rate(attempt, ceiling, minute, short, most_rates=14):
    """Doubles or halves from the target until it finds both sides, halves the gap with short runs, and then has the rate that
    was found confirmed by minutes: two that hold, out of at most three. One good attempt is enough for the short runs, as they
    only say where to look. It is not for the answer, also if that is the target or below it.

    @param attempt called with a rate, seconds and the number of the attempt, says whether it held
    @param most_rates tried with short runs
    """
    def holds(rate, seconds, needed=1):
        good = 0
        for number in range(1, ATTEMPTS + 1):
            good += attempt(rate, seconds, number)
            # Settled, if the attempts that are left cannot change it.
            if good == needed or good + ATTEMPTS - number < needed:
                break
        return good == needed

    def sustains(rate):
        return holds(rate, minute, verdict.GOOD_MINUTES)

    # The target first, for whole minutes, whatever comes of the rest.
    confirmed = held = verdict.BUSIEST_SECOND if sustains(verdict.BUSIEST_SECOND) else None
    failed = None if held else verdict.BUSIEST_SECOND
    for _ in range(most_rates):
        rate = lower(failed, 0.5) if held is None else verdict.next_rate(held, failed, ceiling)
        if rate is None:
            break
        if holds(rate, short):
            held = rate
        else:
            failed = rate

    # So far we only know where to look. Down from there in longer and longer strides until one is sustained.
    rate, stride, failed = held, 0.05, None
    while rate is not None and rate > (confirmed or 0):
        if sustains(rate):
            confirmed = rate
            break
        failed = rate
        rate = lower(rate, stride)
        stride = min(0.5, 2 * stride)
    # The last stride may have been too long.
    while confirmed and failed and (rate := verdict.next_rate(confirmed, failed, ceiling)):
        if sustains(rate):
            confirmed = rate
        else:
            failed = rate
    return confirmed

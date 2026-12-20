"""Looks for the highest rate that holds for a whole minute. What a run is, the caller knows."""
import verdict

#: A rate fails only if it fails this often in a row. One stall that has nothing to do with the rate must not settle it.
ATTEMPTS = 3
#: Less than this a second is not worth looking for.
LOWEST = 500


def lower(rate, stride):
    """None if there is nothing lower to try."""
    return max(LOWEST, verdict.rounded(rate * (1 - stride))) if rate > LOWEST else None


def highest_rate(attempt, ceiling, minute, short, most_rates=14):
    """Doubles or halves from the target until it finds both sides, halves the gap with short runs, and then has the rate that
    was found confirmed by a minute. Every rate gets its minute before it is the answer, also one below the target.

    @param attempt called with a rate, seconds and the number of the attempt, says whether it held
    @param most_rates tried with short runs
    """
    def holds(rate, seconds):
        return any(attempt(rate, seconds, number) for number in range(1, ATTEMPTS + 1))

    # The target first, for the whole minute, whatever comes of the rest.
    confirmed = held = verdict.BUSIEST_SECOND if holds(verdict.BUSIEST_SECOND, minute) else None
    failed = None if held else verdict.BUSIEST_SECOND
    for _ in range(most_rates):
        rate = lower(failed, 0.5) if held is None else verdict.next_rate(held, failed, ceiling)
        if rate is None:
            break
        if holds(rate, short):
            held = rate
        else:
            failed = rate

    # So far we only know where to look. Down from there in longer and longer strides until a minute holds.
    rate, stride, failed = held, 0.05, None
    while rate is not None and rate > (confirmed or 0):
        if holds(rate, minute):
            confirmed = rate
            break
        failed = rate
        rate = lower(rate, stride)
        stride = min(0.5, 2 * stride)
    # The last stride may have been too long.
    while confirmed and failed and (rate := verdict.next_rate(confirmed, failed, ceiling)):
        if holds(rate, minute):
            confirmed = rate
        else:
            failed = rate
    return confirmed

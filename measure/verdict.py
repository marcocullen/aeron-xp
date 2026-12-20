"""What a step means: whether it held, what gave way first, and how many clients that makes. No input or output here."""

TARGET_P99_NANOS = 1_000_000
BUSIEST_SECOND = 10_000
REQUESTS_OF_A_CLIENT = 2
SUSTAINED_SECONDS = 60
#: As in the simulator's own report. Beyond it a thread has no room for what comes unevenly.
NEAR_LIMIT = 0.85
MACHINE_NEAR_LIMIT = 0.9
#: More than this from other programs, in processors, and the figures are not only ours.
QUIET_PROCESSORS = 1.0


def holds(phase, accounting=None):
    """Everything answered, rightly and accounted for, nothing refused as too much, and fast enough."""
    return not why_not(phase, accounting)


def why_not(phase, accounting=None):
    reasons = []
    for label, text in (('wrong', 'WRONG answers'), ('unmatched', 'answers to nothing that was asked'), ('malformed', 'unreadable answers')):
        if phase[label] > 0:
            reasons.append(f'{phase[label]} {text}')
    if phase['checks']['wrong'] > 0:
        reasons.append(f"{phase['checks']['wrong']} WRONG prices")
    if not phase['right'] and not reasons:
        reasons.append('not right: not accounted for, or too many prices that could not be checked')
    if accounting is not None and not accounting['complete']:
        reasons.append('not accounted for on both sides')
    for label, text in (('notSent', 'not sent'), ('unanswered', 'without an answer'), ('timeouts', 'timeouts'), ('lost', 'lost'),
                        ('disconnected', 'cut off')):
        if phase[label] > 0:
            reasons.append(f'{phase[label]} {text}')
    for status in ('BUSY', 'NOT_READY'):
        if phase['answers'][status] > 0:
            reasons.append(f"{phase['answers'][status]} {status}")
    if phase['answered'] != phase['due'] and not reasons:
        reasons.append(f"{phase['due'] - phase['answered']} not accounted for")
    p99 = phase['roundTripFromTimetableNanos']['p99']
    if p99 >= TARGET_P99_NANOS:
        reasons.append(f'p99 {p99 / 1e6:.2f} ms')
    return reasons


def gauges(step, instance):
    """How close each part was to its limit, as a share of it. None where it is not known."""
    phase, used = step['phase'], step.get('used') or {}
    service = (step.get('service') or {}).get(instance) or {}

    def working(label):
        return service[label] / 1e9 if label in service else None
    return {
        'service thread': working('serviceWorkingNanos'),
        "service's Media Driver": working('driverWorkingNanos'),
        "simulator's thread": phase['busy']['loadThread'],
        "simulator's Media Driver": phase['busy']['driverThreadWorking'],
        'machine': used.get('machineBusy'),
    }


def gave_way(step, instance):
    """Which part ran out first, or None if the step held. The simulator and the machine come first: if one of them was at its
    limit, a step that failed says nothing about the service. Datagrams count only where they were lost: the feed handler's are
    no reason for a late answer."""
    if holds(step['phase'], step.get('accounting')):
        return None
    near = gauges(step, instance)
    over = {name for name, share in near.items()
            if share is not None and share > (MACHINE_NEAR_LIMIT if name == 'machine' else NEAR_LIMIT)}
    if step['phase']['gaveWay'] == 'SIMULATOR' or any(name.startswith('simulator') for name in over):
        return 'simulator'
    for name in ('machine', 'service thread', "service's Media Driver"):
        if name in over:
            return name
    if drops_of(step, 'load'):
        return "simulator's UDP buffer"
    if drops_of(step, instance):
        return "service's UDP buffer"
    if ((step.get('used') or {}).get('otherProgramsProcessors') or 0) > QUIET_PROCESSORS:
        return 'not known, with other programs busy'
    return 'not known: no part was at its limit'


def drops_of(step, name):
    """Datagrams lost in a full buffer of this process's own sockets. None if unknown."""
    return (((step.get('used') or {}).get('processes') or {}).get(name) or {}).get('udpDrops')


#: With anything else the service might have managed more.
THE_SERVICE = ('service thread', "service's Media Driver", "service's UDP buffer")


def blamed(attempts):
    """What gave way at a rate that failed in each of these attempts. The service only if it was the service each time."""
    causes = [each['gaveWay'] for each in attempts]
    return next((each for each in causes if each not in THE_SERVICE), causes[0])


def capacity(steps, ceiling):
    """From all steps of the search: the highest rate that held for a minute, and what that makes. A rate that failed and then
    held has held. One that held for seconds but never for its minute has failed."""
    def is_minute(each):
        return each['phase']['seconds'] >= each['sustainedSeconds']
    confirmed = [each for each in steps if each['held'] and is_minute(each)]
    best = max((each['rate'] for each in confirmed), default=None)
    tries = {}
    for each in steps:
        tries.setdefault((each['rate'], is_minute(each)), []).append(each)
    above = [key for key, attempts in tries.items() if not any(each['held'] for each in attempts) and key[0] > (best or 0)]
    first = min(above, default=None)
    cause = blamed(tries[first]) if first else f'nothing up to {ceiling:,} a second, the most these clients may ask for'
    return {
        'sustainedPerSecond': best,
        'clientsSupported': None if best is None else best // REQUESTS_OF_A_CLIENT,
        'lowerBound': best is not None and cause not in THE_SERVICE,
        'gaveWayFirst': cause,
        'firstThatFailedPerSecond': first[0] if first else None,
        'triesOfTheFirstThatFailed': len(tries[first]) if first else 0,
        # So that nobody takes a rate that held once in three times for one that always does.
        'minutesTriedAtThatRate': 0 if best is None else len(tries[best, True]),
        'targetMet': (best or 0) >= BUSIEST_SECOND,
    }


def next_rate(held, failed, ceiling, closeness=0.05):
    """The next rate to try between the highest that held and the lowest that did not, or None if they are close enough."""
    if failed is None:
        return min(ceiling, held * 2) if held < ceiling else None
    middle = rounded((held + failed) / 2)
    return None if failed - held <= closeness * held or not held < middle < failed else middle


def rounded(rate):
    """No finer than anybody needs, and fine enough to come within 5%."""
    return int(round(rate, -3 if rate >= 20_000 else -2 if rate >= 5_000 else -1))


def accounting(phases, before, after, instances):
    """Every request in exactly one place, on both sides. `before` and `after` are the instances' counters."""
    sent = sum(each['sent'] + each['secondAttempts'] for each in phases)
    sides = {}
    for name in instances:
        changed = {label: after[name][label] - before[name].get(label, 0) for label in after[name]}
        answered = sum(count for label, count in changed.items() if label.startswith('answered'))
        sides[name] = {
            'received': changed['requestsReceived'], 'answered': answered,
            'unreadable': changed['requestsUnreadable'], 'answersDropped': changed['answersDropped'],
            'adds up': changed['requestsReceived'] == answered + changed['requestsUnreadable'] + changed['answersDropped'],
        }
    received = sum(each['received'] for each in sides.values())
    return {
        'simulator': {
            'due': sum(each['due'] for each in phases), 'answered': sum(each['answered'] for each in phases),
            'unanswered': sum(each['unanswered'] for each in phases), 'notSent': sum(each['notSent'] for each in phases),
            'lost': sum(each['lost'] for each in phases), 'adds up': all(each['accountedFor'] for each in phases),
        },
        'instances': sides,
        'attemptsSent': sent, 'attemptsReceived': received, 'lostOnTheWay': sent - received,
        'complete': sent == received and all(each['adds up'] for each in sides.values())
        and all(each['accountedFor'] for each in phases),
    }


PARTS = [
    ('marketToEngineNanos', 'Market to engine'), ('pricingNanos', 'Pricing'), ('throttleNanos', '*Held by the throttle*'),
    ('toServiceNanos', 'To the service'), ('shelfNanos', '*On the shelf*'), ('answeringNanos', 'Answering'),
    ('flightNanos', 'Flight'),
]


def adds_up(journey):
    return sum(journey[label] for label, _ in PARTS) == journey['wholeNanos']

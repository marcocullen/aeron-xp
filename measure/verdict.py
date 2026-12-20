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


def holds(phase):
    """Everything answered, nothing refused as too much, and fast enough."""
    return not why_not(phase)


def why_not(phase):
    reasons = []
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
    limit, a step that failed says nothing about the service."""
    if holds(step['phase']):
        return None
    near = gauges(step, instance)
    over = {name for name, share in near.items()
            if share is not None and share > (MACHINE_NEAR_LIMIT if name == 'machine' else NEAR_LIMIT)}
    if step['phase']['gaveWay'] == 'SIMULATOR' or any(name.startswith('simulator') for name in over):
        return 'simulator'
    for name in ('machine', 'service thread', "service's Media Driver"):
        if name in over:
            return name
    used = step.get('used') or {}
    if (used.get('udpDrops') or 0) > 0:
        return 'a UDP buffer'
    if (used.get('otherProgramsProcessors') or 0) > QUIET_PROCESSORS:
        return 'unknown, with other programs busy'
    return 'unknown: no part was at its limit'


#: Then the service might have managed more.
NOT_THE_SERVICE = ('simulator', 'machine', 'unknown, with other programs busy')


def capacity(steps, ceiling):
    """From all steps of the search: the highest rate that held for a minute, and what that makes."""
    confirmed = [each for each in steps if each['held'] and each['phase']['seconds'] >= each['sustainedSeconds']]
    failed = sorted((each for each in steps if not each['held']), key=lambda each: each['rate'])
    if not confirmed:
        return {'sustainedPerSecond': None, 'clientsSupported': None, 'lowerBound': False,
                'gaveWayFirst': failed[0]['gaveWay'] if failed else None,
                'firstThatFailedPerSecond': failed[0]['rate'] if failed else None, 'targetMet': False}
    best = max(each['rate'] for each in confirmed)
    above = [each for each in failed if each['rate'] > best]
    first = above[0] if above else None
    return {
        'sustainedPerSecond': best,
        'clientsSupported': best // REQUESTS_OF_A_CLIENT,
        'lowerBound': first is None or first['gaveWay'] in NOT_THE_SERVICE,
        'gaveWayFirst': first['gaveWay'] if first else f'nothing up to {ceiling} a second, the most these clients may ask for',
        'firstThatFailedPerSecond': first['rate'] if first else None,
        'targetMet': best >= BUSIEST_SECOND,
    }


def next_rate(held, failed, ceiling, closeness=0.05):
    """The next rate to try between the highest that held and the lowest that did not, or None if they are close enough."""
    if failed is None:
        return min(ceiling, held * 2) if held < ceiling else None
    if failed - held <= closeness * held:
        return None
    middle = (held + failed) / 2
    return int(round(middle, -3 if middle >= 20_000 else -2))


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

"""The results for people. Every figure that was measured is here or in results.jsonl, also the bad ones."""
import verdict

STATUSES = ('QUOTED', 'NO_MATCH', 'NO_PRICE', 'BUSY', 'NOT_READY', 'UNKNOWN_CLIENT', 'BAD_REQUEST')
TIERS = ('Platinum', 'Gold', 'Silver', 'Bronze')


def time_of(nanos):
    if nanos is None:
        return '–'
    for size, unit in ((1e9, 's'), (1e6, 'ms'), (1e3, 'µs')):
        if abs(nanos) >= size:
            return f'{nanos / size:.3g} {unit}' if abs(nanos) < 999.5 * size else f'{nanos / size:.0f} {unit}'
    return f'{nanos:.0f} ns'


def share(value):
    return '–' if value is None else f'{100 * value:.0f}%'


def whole(value):
    return '–' if value is None else f'{value:,.0f}'


def percentiles(times):
    return [time_of(times[each]) for each in ('p50', 'p99', 'p999')] if times else ['–'] * 3


def table(head, rows):
    lines = ['| ' + ' | '.join(head) + ' |', '|' + '---|' * len(head)]
    return '\n'.join(lines + ['| ' + ' | '.join(str(cell) for cell in row) + ' |' for row in rows]) + '\n'


def line_about(run):
    phase = run['phase']
    p50, p99, p999 = percentiles(phase['roundTripFromTimetableNanos'])
    return (f"{whole(phase['requestedPerSecond'])}/s for {phase['seconds']:.0f} s: {whole(phase['answered'])} of {whole(phase['due'])} "
            f"answered, p50 {p50}, p99 {p99}, p99.9 {p999}"
            + ''.join(f', {reason}' for reason in verdict.why_not(phase) if not reason.startswith('p99')))


# --- One section for each part

def machine(result):
    return ('## The machine\n\n' + table(['', ''], [
        ['Processor', f"{result['processor']}, {result['cores'] or '?'} cores, {result['processors']} processors"],
        ['Memory', f"{result['memoryGB']} GB"], ['System', result['system']], ['Java', result['java']],
        ['Frequency governor', result['governor'] or '–'],
        ['Largest UDP receive buffer', f"{whole(result['largestUdpReceiveBuffer'])} bytes"],
        ['Vendor', f"{whole(result['ticksPerSecond'])} ticks a second"],
    ]))


def noise(results):
    """What else ran before each run, and while it ran."""
    rows = []
    waited = False
    for result in results:
        for each in result.get('states', [result]):
            if 'before' in each:
                used = each.get('used') or {}
                during = used.get('otherProgramsProcessors')
                busiest_ = used.get('otherProgramsByKind') or each['before']['otherProgramsByKind']
                kinds = ', '.join(f'{name} {value}' for name, value in list(busiest_.items())[:4])
                name = each.get('state') or f"{result['part']}, {whole(result['rate'])}/s"
                rows.append([name, each['before']['loadAverage'][0], each['before']['otherProgramsProcessors'],
                             '–' if during is None else during, share(used.get('somethingWaitedForAProcessor')), kinds or 'nothing'])
    if not rows:
        return ''
    most = max(max(row[2], 0 if row[3] == '–' else row[3]) for row in rows)
    text = '' if most <= verdict.QUIET_PROCESSORS else \
        f'\n**Not quiet:** other programs used up to {most} processors. The figures are not only ours.\n'
    return ('## What else was running\n\nIn processors, each fully used, just before each run and during it. "Waited" is the share of the time in which '
            'something had to wait for a processor, ours or not. It also shows programs that live too short to be seen.\n' + text + '\n'
            + table(['Run', 'Load average', 'Other programs before', 'During', 'Waited', 'The busiest kinds'], rows))


def memory(result):
    processes = sorted(result['processesMB'].items(), key=lambda each: -each[1])
    verdict_ = 'under' if result['underLimit'] else '**OVER**'
    return (f"## Memory\n\nAt most {whole(result['totalMB'])} MB, {verdict_} the limit of {whole(result['limitMB'])} MB: "
            f"{whole(result['sharedMB'])} MB shared memory of the Media Drivers, and "
            + ', '.join(f'{name} {value}' for name, value in processes) + '.\n')


def engine(result):
    def row(name, pick):
        return [name] + [pick(state) for state in result['states']]

    def from_(side, label):
        return lambda state: whole(state[side].get(label))

    def stage(label, which):
        return lambda state: time_of((state[label] or {}).get(which))
    rows = [
        row('Ticks received by the feed handler, a second', from_('feedHandler', 'received')),
        row('Vendor ticks missed, a second', from_('feedHandler', 'ticksMissed')),
        row('Feed handler waited for the engine, a second', from_('feedHandler', 'backPressured')),
        row('Quotes received by the engine, a second', from_('engine', 'received')),
        *[row(f'Sent to {tier}, a second', from_('engine', f'sent{tier}')) for tier in TIERS],
        row('Client quotes refused, a second', from_('engine', 'booksRefused')),
        row('Tick to quote, p50', stage('tickToQuote', 'p50')), row('Tick to quote, p99', stage('tickToQuote', 'p99')),
        row('Feed handler to engine, p99', stage('feedToEngine', 'p99')),
        row('Datagrams dropped, whole machine', lambda state: whole((state['used'] or {}).get('udpDrops'))),
        row('Engine, processors', lambda state: ((state['used'] or {}).get('processes', {}).get('engine') or {}).get('processors', '–')),
        row('Machine busy', lambda state: share((state['used'] or {}).get('machineBusy'))),
    ]
    return ('## The engine, with and without requests\n\nTimes are those of the median second.\n\n'
            + table([''] + [state['state'] for state in result['states']], rows)
            + f"\nTiming records the engine lost in all: {whole(result['lostTimingRecords'])}.\n"
            + ''.join(load_of(state) for state in result['states'] if 'load' in state))


def load_of(state):
    """Whether the requests of the last column were really asked and answered."""
    load = state['load']
    return (f"\nThe simulator with {state['state']}: {line_about(load)}. "
            + ('It held.' if load['held'] else f"**It did not hold: {', '.join(load['whyNot'])}. So the last column is not what it says.**")
            + '\n' + accounting(load))


def vendor_to_client(phase, title):
    rows = []
    for tier in TIERS:
        one = phase['vendorToClient'][tier]
        if one['wholeNanos']['count']:
            rows.append([tier, whole(one['wholeNanos']['count']), *percentiles(one['wholeNanos']), *percentiles(one['withoutWaitsNanos'])])
    return f'{title}\n\n' + table(['Tier', 'Prices', 'Whole p50', 'p99', 'p99.9', 'Without the waits p50', 'p99', 'p99.9'], rows) + doubts(phase)


def doubts(phase):
    """What is not in the table, or makes it doubtful."""
    journeys = phase['vendorToClient']
    unknown = journeys['Unknown']['wholeNanos']['count']
    without = phase['answers']['QUOTED'] - sum(each['wholeNanos']['count'] for each in journeys.values())
    negative = sum(each[times]['negative'] for each in journeys.values() for times in ('wholeNanos', 'withoutWaitsNanos'))
    texts = []
    if unknown:
        texts.append(f'{whole(unknown)} answers from a tier that the simulator did not know, not in the table.')
    if without:
        texts.append(f'{whole(without)} quoted answers without these times, not in the table.')
    if negative:
        texts.append(f'**{whole(negative)} times below 0, counted as 0. If that is more than a few, the clocks do not compare.**')
    return '\n' + ' '.join(texts) + '\n' if texts else ''


def one_answer(phase):
    tiers = [tier for tier in TIERS if phase['vendorToClient'][tier]['oneAnswer']]
    journeys = [phase['vendorToClient'][tier]['oneAnswer'] for tier in tiers]
    if not tiers:
        return ''
    rows = [[name] + [time_of(each[label]) for each in journeys] for label, name in verdict.PARTS]
    rows.append(['**Whole**'] + [f"**{time_of(each['wholeNanos'])}**" for each in journeys])
    rows.append(['Without the two waits'] + [time_of(each['withoutWaitsNanos']) for each in journeys])
    right = all(verdict.adds_up(each) for each in journeys)
    return ('\nOne answer of each tier, near the median, in parts. ' + ('They add up to the whole.' if right else '**They do not add up.**')
            + ' The waits, in italics, are chosen.\n\n' + table(['Part'] + tiers, rows))


def accounting(result):
    if 'accounting' not in result:
        return ''
    account = result['accounting']
    ours = account['simulator']
    sides = '; '.join(f"{name} received {whole(each['received'])} and answered {whole(each['answered'])}, "
                      f"{each['unreadable']} unreadable, {each['answersDropped']} answers dropped"
                      for name, each in account['instances'].items() if each['received'])
    return (f"\nAccounted for, warm-up included: {whole(ours['due'])} due, {whole(ours['answered'])} answered, "
            f"{ours['unanswered']} unanswered, {ours['notSent']} not sent. {sides}. "
            f"{account['lostOnTheWay']} lost on the way. " + ('**Complete.**' if account['complete'] else '**NOT COMPLETE.**') + '\n')


def step_row(result):
    phase, near = result['phase'], verdict.gauges(result, 'rfq-1')
    attempt = f", attempt {result['attempt']}" if result.get('attempt', 1) > 1 else ''
    return [whole(result['rate']), f"{phase['seconds']:.0f} s{attempt}", 'yes' if result['held'] else 'no: ' + ', '.join(result['whyNot']),
            *percentiles(phase['roundTripFromTimetableNanos']), time_of(phase['latenessNanos']['p99']),
            *[share(near[each]) for each in ('service thread', "service's Media Driver", "simulator's thread",
                                             "simulator's Media Driver", 'machine')],
            f"{whole(verdict.drops_of(result, 'rfq-1'))}, {whole(verdict.drops_of(result, 'load'))}", result['gaveWay'] or '–']


STEP_HEAD = ['Requests a second', 'For', 'Held', 'p50', 'p99', 'p99.9', 'Sent late, p99', 'Service thread', 'Its Media Driver',
             'Simulator thread', 'Its Media Driver', 'Machine', 'UDP drops: service, simulator', 'Gave way']


def run_of(title, text):
    """The section of a part that is one run."""
    def section(result):
        answers = ', '.join(f"{whole(result['phase']['answers'][each])} {each}" for each in STATUSES if result['phase']['answers'][each])
        return f'## {title}\n\n{text(result)}\n\n' + table(STEP_HEAD, [step_row(result)]) + f'\nAnswers: {answers}.\n' \
            + processors(result) + accounting(result)
    return section


def processors(result):
    used = result.get('used')
    if not used:
        return '\nToo short to say what each process used.\n'
    each = sorted(used['processes'].items(), key=lambda item: -item[1]['processors'])
    dropped = [f"{name} {value['udpDrops']}" for name, value in each if value['udpDrops']]
    return ('\nProcessors used: ' + ', '.join(f"{name} {value['processors']:.2f}" for name, value in each) + '.'
            + (f" Datagrams lost in a full buffer of: {', '.join(dropped)}. Aeron sends those again." if dropped else '') + '\n')


def busiest(result):
    return run_of('A minute at the busiest second', lambda each: 'One instance takes all of it, the other one is idle.')(result) \
        + vendor_to_client(result['phase'], '\n**Vendor to client**, the best match of each answer:') + one_answer(result['phase'])


def burst(result):
    calm = percentiles(result['calm']['roundTripFromTimetableNanos'])
    text = (f"{whole(result['phase']['due'])} requests within a second, two from every client, straight out of "
            f"{whole(result['calm']['requestedPerSecond'])} a second. In the calm: p50 {calm[0]}, p99 {calm[1]}, p99.9 {calm[2]}.\n\n"
            f"In the burst: {checked(result['phase']['checks'])}\n\nIn the calm: {checked(result['calm']['checks'])}")
    return run_of('The busiest second as a burst', lambda each: text)(result) \
        + vendor_to_client(result['phase'], '\n**Vendor to client** in the burst:')


def one_client(result):
    heavy = result['phase']['heavyClient']
    return (f"Client 1 sent {whole(heavy['sent'])}, and {whole(heavy['BUSY'])} of them were answered BUSY. "
            f"BUSY for all others together: {whole(result['busyForOthers'])}. \"Held\" is about the others.")


def checked(checks):
    """The limit for prices that could not be checked is the simulator's: above 0.1% the run counts as wrong."""
    prices = checks['right'] + checks['wrong'] + checks['unknown']
    text = (f"Prices checked against the tier's quote and the client's record that the answer names: {whole(checks['right'])} right, "
            f"**{whole(checks['wrong'])} wrong**. {whole(checks['outdated'])} of the right ones are from a quote that a newer one had replaced. "
            f"Could not be checked: {whole(checks['unknown'])} of {whole(prices)} prices, {100 * checks['unknownShare']:.3f}% "
            f"({checks['unknownQuote']} quote not heard, {checks['unknownRecord']} record not heard, {checks['unknownEngine']} engine unknown), "
            f"and {whole(checks['skipped'])} answers skipped. ")
    return text + ('Every price was checked.' if checks['unknown'] + checks['skipped'] == 0 else '**So not every price was checked.**')


def overlays(result):
    changes = result['changes']
    text = (f"{whole(changes['accepted'])} changes accepted, {changes['acceptedPerSecond']} a second, {changes['refused']} refused. Instance 1 "
            f"took over {whole(changes['takenOverByInstance1'])}. The control service answered within {changes['httpMillis']['p50']} ms at p50 "
            f"and {changes['httpMillis']['p99']} ms at p99, saved to disk.\n\n"
            + checked(result['phase']['checks']))
    return run_of('100 clients changed a second, under load', lambda each: text)(result)


def kill(result):
    def seconds(value):
        return 'not seen' if value is None else f'{value} s'
    phase = result['phase']
    rows = [
        ['Requests a second to it before', whole(result['askedOfItBeforePerSecond'])],
        ['Requests that timed out there', whole(result['timedOut'])],
        ['Requests cut off there', whole(result['cutOff'])],
        ['Asked again, of the other instance', whole(result['secondAttempts'])],
        ['**Never answered**', f"**{whole(result['unanswered'])}** of {whole(phase['due'])}"],
        ['Slowest answer', time_of(result['slowestAnswerNanos'])],
        ['Round trip of all, p50, p99, p99.9', ', '.join(percentiles(phase['roundTripFromTimetableNanos']))],
        ['From starting it again to ready', seconds(result['secondsFromStartToReady'])],
        ['From starting it again to its first price', seconds(result['secondsFromStartToServing'])],
        ['From the kill to its first price', seconds(result['secondsFromKillToServing'])],
    ]
    answers = ', '.join(f"{whole(phase['answers'][each])} {each}" for each in STATUSES if phase['answers'][each])
    return ('## One instance killed, and started again a second later\n\n`kill -9` in the middle of 10,000 requests a second to both. '
            'An instance says once a second what it did, so the last three are to a second.\n\n' + table(['', ''], rows)
            + f'\nAnswers of both instances: {answers}.\n')


def of(held_of_tried):
    return f'{held_of_tried[0]} of {held_of_tried[1]}'


def clients(result, steps):
    if result['sustainedPerSecond'] is None:
        head = '**No rate that was tried held for the whole time.**'
    else:
        least = 'at least ' if result['lowerBound'] else ''
        head = (f"**One instance sustains {least}{whole(result['sustainedPerSecond'])} requests a second (held in {of(result['minutesHeldOfTried'])} minutes), so it supports "
                f"{least}{whole(result['clientsSupported'])} clients.**")
        if result['lowerBound']:
            head += ' A lower bound: it is not known that the service ran out first.'
    return ('## How many clients\n\n' + head + f"\n\nFirst to give way: {result['gaveWayFirst']}"
            + (f", at {whole(result['firstThatFailedPerSecond'])} a second, held in {of(result['attemptsHeldOfTriedThere'])} attempts"
               if result['firstThatFailedPerSecond'] else '')
            + f". The target of {whole(verdict.BUSIEST_SECOND)} a second is " + ('met' if result['targetMet'] else '**missed**')
            + f" (held in {of(result['targetMinutesHeldOfTried'])} minutes)"
            + f".\n\nSustained means that {verdict.GOOD_MINUTES} runs of {result['confirmSeconds']} s out of at most {result['attemptsEach']} had every request "
            + "answered rightly and accounted for, none BUSY, and a round trip p99 under 1 ms. "
            + f"The steps of {result['searchSeconds']} s only look for where to try that, and there one good attempt of {result['attemptsEach']} is enough. "
            + "Every attempt is in the table. The load is spread over 5,000 clients, none of which asks "
            + 'more than 80% of what it may, so no allowance is the limit. Shares are of the time that a thread had work.\n\n'
            + table(STEP_HEAD, [step_row(each) for each in steps]))


def summary(results, problem=None):
    by_part = {each['part']: each for each in results if each['part'] != 'step'}
    steps = [each for each in results if each['part'] == 'step']
    sections = {
        'clients': lambda each: clients(each, steps), 'busiest': busiest, 'burst': burst,
        'one-pair': run_of('Nearly all for one pair', lambda each: 'Nine in ten requests are for EURUSD.'),
        'one-client': run_of('Nearly all from one client', one_client),
        'overlays': overlays, 'kill': kill, 'engine': engine,
    }
    text = '# RFQ measurements\n\n'
    if by_part['machine']['trial']:
        text += '**A TRIAL to see that the script works, with seconds instead of minutes. NOT A MEASUREMENT.**\n\n'
    if problem:
        text += f'**{problem}**\n\n'
    text += machine(by_part['machine']) + '\n'
    for name, section in sections.items():
        if name in by_part:
            text += section(by_part[name]) + '\n'
    if steps and 'clients' not in by_part:
        text += '## How many clients: not finished\n\n' + table(STEP_HEAD, [step_row(each) for each in steps]) + '\n'
    text += noise(results) + '\n'
    text += 'The logs beside this file hold paths of this machine. Do not publish them.\n\n'
    if 'memory' in by_part:
        text += memory(by_part['memory'])
    return text

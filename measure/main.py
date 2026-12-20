"""./measure-rfq.sh runs this. What is measured and why is in docs/RFQ.md, "How many clients" and "Feature 31 is done when"."""
import argparse
import json
import os
import signal
import sys
import threading
import time

import machine
import report
import verdict
from changes import Changer
from pipeline import CONFIG_CHANNEL, INSTANCES, TIERS_CHANNEL, CannotMeasure, Pipeline

PARTS = {
    'engine': "the engine's rates and losses without any RFQ instance, with two idle ones, and with 10,000 requests a second",
    'busiest': 'a minute at 10,000 requests a second: vendor to client for each tier, and every request accounted for',
    'burst': 'the busiest second out of a calm market',
    'one-pair': 'nine in ten requests for one pair',
    'one-client': 'nine in ten requests from one client',
    'overlays': '100 clients changed a second under load, every answer checked against its quote and record',
    'kill': 'one of two instances killed under load, and started again',
    'clients': 'the highest rate that one instance sustains, and so the number of clients',
}
#: Each client may ask for at most 40 a second, so that no allowance is the limit. See `clients` below.
CEILING = 190_000
SEARCH_SECONDS = 10
WARMUP_SECONDS = 5


class Measurement:
    def __init__(self, options, out):
        self.options = options
        self.out = out
        self.quick = options.quick
        self.minute = 6 if options.quick else verdict.SUSTAINED_SECONDS
        self.results = []
        self.right = True
        self.pipeline = None
        self.loads = 0
        self.streams = 0

    def keep(self, result):
        """On disk at once: what was measured before something went wrong still counts."""
        self.results.append(result)
        with open(os.path.join(self.out, 'results.jsonl'), 'a') as file:
            file.write(json.dumps(result) + '\n')

    def run(self):
        self.keep({'part': 'machine', 'trial': self.quick, 'ticksPerSecond': self.options.ticks, **machine.describe()})
        say('Starting the pipeline')
        self.pipeline = Pipeline(self.options.ticks, self.out)
        try:
            self.pipeline.start_base()
            self.sleep(5 if self.quick else 15, 'Warming up')
            if 'engine' in self.options.parts:
                self.engine()
            else:
                self.start_rfq()
            for part in self.options.parts:
                if part != 'engine':
                    self.part(part)
        finally:
            if self.pipeline.sampler.peak_memory['totalMB']:
                self.keep({'part': 'memory', **self.pipeline.sampler.peak_memory, 'limitMB': 8192,
                           'underLimit': self.pipeline.sampler.peak_memory['totalMB'] < 8192})
            self.pipeline.stop()

    def start_rfq(self):
        self.pipeline.start_rfq()
        # With the gateway's connections, and before any of ours.
        time.sleep(2)
        self.streams = self.pipeline.streams()

    def part(self, name):
        say(f'{name}: {PARTS[name]}')
        getattr(self, name.replace('-', '_'))()

    def sleep(self, seconds, why):
        say(f'  {why}, {seconds} s')
        time.sleep(seconds)
        self.pipeline.check_alive()

    # --- One run of the simulator

    def load(self, rate, seconds, scenario='steady', instances=(1,), check_one_in=None, meanwhile=None, warmup=WARMUP_SECONDS):
        """Runs the simulator once, and says what it saw and what everything else did meanwhile.

        @param meanwhile called with nothing when the phase that counts has begun, on this thread
        """
        pipeline = self.pipeline
        pipeline.check_alive()
        pipeline.await_goodbye(self.streams)
        before_run = machine.quiet_check(pipeline.pids().values())
        if before_run['otherProgramsProcessors'] > verdict.QUIET_PROCESSORS:
            say(f"  Not quiet: other programs use {before_run['otherProgramsProcessors']} processors")
        self.loads += 1
        out = os.path.join(self.out, 'logs', f'load-{self.loads}.jsonl')
        arguments = [f'scenario={scenario}', f'rate={rate}', f'seconds={seconds}', f'warmup={warmup}', f'out={out}',
                     'requests=' + ','.join(f'aeron:udp?endpoint=localhost:4003{each}' for each in instances),
                     'answers=' + ','.join(f'aeron:udp?control-mode=response|control=localhost:4004{each}' for each in instances),
                     f'clientsFrom={CONFIG_CHANNEL}']
        if check_one_in:
            arguments += [f'quotesFrom={TIERS_CHANNEL}', f'checkOneIn={check_one_in}']
        counted_before = pipeline.counters_after(time.time())
        process = pipeline.start('load', pipeline.java('load', '512m', 'org.starquake.rfqload.RfqLoadMain', *arguments),
                                 stdout=-1, text=True)
        watchdog = threading.Timer(seconds + warmup + 90, process.kill)
        watchdog.start()
        ended = {}
        try:
            with open(os.path.join(self.out, 'logs', f'load-{self.loads}.log'), 'w') as log:
                for line in process.stdout:
                    log.write(line)
                    name, _, rest = line.partition(': ')
                    if ' asked for, ' in rest:
                        ended[name] = time.time()
                    elif meanwhile and line.startswith(scenario + ' '):
                        meanwhile()
                        meanwhile = None
            code = process.wait()
        finally:
            watchdog.cancel()
            pipeline.forget('load')
        pipeline.check_alive()
        if code not in (0, 2):
            raise CannotMeasure(f'The simulator stopped with code {code}. See {self.out}/logs/load-{self.loads}.log')
        self.right &= code == 0
        with open(out) as file:
            phases = [json.loads(line) for line in file]
        # The last answers of a phase may take a moment, and so may the line that says it is over.
        runs = []
        for phase in phases:
            end = ended[phase['phase']] - 0.5
            start = end - phase['seconds'] + 1
            runs.append({
                'phase': phase,
                'used': pipeline.sampler.window(start, end),
                'service': {name: pipeline.rates(name, start, end) for name in INSTANCES},
                'stages': {f'{name} {key}': pipeline.stage(name, key, start, end) for name in INSTANCES
                           for key in ('rfq.hop', 'rfq.shelf', 'rfq.answer')},
                'engine': self.engine_in(start, end),
            })
        result = {'before': before_run, 'runs': runs, 'countedBefore': counted_before,
                  'endedAt': max(ended.values())}
        say('  ' + report.line_about(runs[-1]))
        return result

    def account(self, loaded):
        after = self.pipeline.counters_after(loaded['endedAt'] + 0.5)
        result = verdict.accounting([each['phase'] for each in loaded['runs']], loaded['countedBefore'], after, INSTANCES)
        self.right &= result['complete']
        if not result['complete']:
            say(f'  NOT ACCOUNTED FOR: {json.dumps(result)}')
        return result

    def plain(self, part, rate, seconds, accounted=True, **options):
        """A run, kept with everything about it."""
        loaded = self.load(rate, seconds, **options)
        run = loaded['runs'][-1]
        result = {'part': part, 'rate': rate, 'before': loaded['before'], **run, 'held': verdict.holds(run['phase']),
                  'whyNot': verdict.why_not(run['phase']), 'gaveWay': verdict.gave_way(run, 'rfq-1')}
        if accounted:
            result['accounting'] = self.account(loaded)
        return result, loaded

    # --- The parts

    def engine_in(self, start, end):
        engine = self.pipeline.rates('engine-1', start, end) or {}
        feed = self.pipeline.rates('feed-handler-1', start, end) or {}
        wanted = ('received', 'conflated', 'booksTaken', 'booksRefused', 'clientBackPressured', 'clientNotConnected',
                  'sentPlatinum', 'sentGold', 'sentSilver', 'sentBronze')
        return {
            'engine': {label: round(engine[label], 1) for label in wanted if label in engine},
            'feedHandler': {label: round(feed[label], 1)
                            for label in ('received', 'published', 'ticksMissed', 'backPressured', 'notConnected') if label in feed},
            'tickToQuote': self.pipeline.stage('engine-1', 'total.tick-to-quote', start, end),
            'feedToEngine': self.pipeline.stage('engine-1', 'engine.hop', start, end),
        }

    def engine(self):
        say(f"engine: {PARTS['engine']}")
        states = []

        def watch(name):
            before = machine.quiet_check(self.pipeline.pids().values())
            start = time.time()
            self.sleep(self.minute, f'  {name}')
            states.append({'state': name, 'before': before, 'used': self.pipeline.sampler.window(start, time.time()),
                           **self.engine_in(start, time.time())})
        watch('no RFQ instance')
        self.start_rfq()
        self.sleep(5, 'Both instances are ready')
        watch('two idle instances')
        loaded = self.load(verdict.BUSIEST_SECOND, self.minute)
        run = loaded['runs'][-1]
        states.append({'state': f'{verdict.BUSIEST_SECOND:,} requests a second', 'before': loaded['before'], 'used': run['used'],
                       **run['engine']})
        self.keep({'part': 'engine', 'states': states,
                   'lostTimingRecords': (self.pipeline.heard('engine-1') or {}).get('lostRecords')})

    def busiest(self):
        result, _ = self.plain('busiest', verdict.BUSIEST_SECOND, self.minute)
        result['addsUp'] = {tier: verdict.adds_up(each['oneAnswer']) for tier, each in result['phase']['vendorToClient'].items()
                            if each['oneAnswer']}
        self.keep(result)

    def burst(self):
        result, loaded = self.plain('burst', 100, 5 if self.quick else 30, scenario='burst')
        result['calm'] = loaded['runs'][-2]['phase']
        result['rate'] = result['phase']['requestedPerSecond']
        self.keep(result)

    def one_pair(self):
        self.keep(self.plain('one-pair', verdict.BUSIEST_SECOND, self.minute, scenario='one-pair')[0])

    def one_client(self):
        result, _ = self.plain('one-client', verdict.BUSIEST_SECOND, self.minute, scenario='one-client')
        phase = result['phase']
        # The client's own refusals are what should happen. Nobody else's are.
        result['busyForOthers'] = phase['answers']['BUSY'] - phase['heavyClient']['BUSY']
        others = {**phase, 'answers': {**phase['answers'], 'BUSY': result['busyForOthers']}}
        result.update(held=verdict.holds(others), whyNot=verdict.why_not(others),
                      gaveWay=verdict.gave_way({**result, 'phase': others}, 'rfq-1'))
        self.keep(result)

    def overlays(self):
        changer = Changer(100)
        changer.prepare()
        before = self.pipeline.counters('rfq-1')['clientsForwarded']
        try:
            result, _ = self.plain('overlays', verdict.BUSIEST_SECOND, self.minute, check_one_in=1, meanwhile=changer.start)
        finally:
            if changer.started:
                changer.stop()
        after = self.pipeline.counters_after(time.time() + 0.5)['rfq-1']['clientsForwarded']
        checks = result['phase']['checks']
        result['changes'] = {**changer.result(), 'takenOverByInstance1': after - before}
        result['everyPriceChecked'] = sum(checks[label] for label in ('unknownQuote', 'unknownEngine', 'unknownRecord', 'skipped')) == 0
        self.keep(result)
        changer.put_back()

    def kill(self):
        """Both instances asked, one killed. A second, small simulator asks only the one that was started again: those who have
        moved to the other instance stay there, so nobody else would find out when it serves."""
        pipeline = self.pipeline
        moments = {}
        after_start = 3 if self.quick else 15
        seconds = after_start + (25 if self.quick else 45)
        prober = {}

        def kill_and_start_again():
            time.sleep(after_start)
            last = pipeline.heard('rfq-1')
            moments['askedBefore'] = (pipeline.rates('rfq-1', time.time() - 3, time.time()) or {}).get('requestsReceived')
            moments['killed'] = time.time()
            pipeline.kill('rfq-1')
            time.sleep(1)
            moments['started'] = time.time()
            pipeline.start('rfq-1')

            def ask():
                asking = pipeline.start('prober', pipeline.java(
                    'prober', '256m', 'org.starquake.rfqload.RfqLoadMain', 'scenario=calm', 'rate=100', 'seconds=15', 'warmup=0',
                    'connections=1', 'requests=aeron:udp?endpoint=localhost:40031',
                    'answers=aeron:udp?control-mode=response|control=localhost:40041'))
                prober['code'] = asking.wait()
                pipeline.forget('prober')

            def is_new(each):
                return each['heard'] > moments['started'] and each['counters']['quotesReceived'] < last['counters']['quotesReceived']

            def watch():
                # A counter that starts anew is the new one's. What it says comes once a second.
                while len(moments) < 6 and time.time() < moments['started'] + 60 and not pipeline.stopping:
                    for message in pipeline.messages[-3:]:
                        each = message['processes'].get('rfq-1')
                        if each and is_new(each):
                            if each['counters']['ready'] > 0:
                                moments.setdefault('ready', each['heard'])
                            if each['counters']['answeredQuoted'] > 0:
                                moments.setdefault('served', each['heard'])
                    time.sleep(0.1)
            for task in (ask, watch):
                threading.Thread(target=task, daemon=True).start()

        loaded = self.load(verdict.BUSIEST_SECOND, seconds, instances=(1, 2), meanwhile=kill_and_start_again)
        give_up = time.time() + 45
        while 'code' not in prober and time.time() < give_up:
            time.sleep(0.2)
        run = loaded['runs'][-1]
        phase = run['phase']
        since = lambda name, start: round(moments[name] - moments[start], 1) if name in moments else None
        self.keep({
            'part': 'kill', 'rate': verdict.BUSIEST_SECOND, 'before': loaded['before'], **run,
            'askedOfItBeforePerSecond': moments.get('askedBefore'),
            'timedOut': phase['timeouts'], 'cutOff': phase['disconnected'], 'secondAttempts': phase['secondAttempts'],
            'unanswered': phase['unanswered'], 'slowestAnswerNanos': phase['roundTripFromTimetableNanos']['max'],
            'secondsFromStartToReady': since('ready', 'started'), 'secondsFromStartToServing': since('served', 'started'),
            'secondsFromKillToServing': since('served', 'killed'), 'precisionSeconds': 1,
        })
        pipeline.await_that('rfq-1 to be ready again', lambda: pipeline.is_ready('rfq-1'), 30)

    def clients(self):
        """Doubles the rate until it does not hold, halves the gap, and confirms with a minute.

        No client's allowance is the limit: the load is spread over 5,000 clients, none of which asks more than 80% of what it
        may, and the simulator refuses a rate at which that would not be so. Each step also counts refusals for a client's rate.
        """
        steps = []

        def step(rate, seconds):
            result, _ = self.plain('step', rate, seconds)
            result['sustainedSeconds'] = self.minute
            result['overAllowancePerSecond'] = ((result['service'] or {}).get('rfq-1') or {}).get('busyOverRate')
            steps.append(result)
            self.keep(result)
            return result['held']

        search_seconds = 4 if self.quick else SEARCH_SECONDS
        # The target first, for the whole minute, whatever comes of the rest.
        held = verdict.BUSIEST_SECOND if step(verdict.BUSIEST_SECOND, self.minute) else None
        failed = None if held else verdict.BUSIEST_SECOND
        rate = verdict.BUSIEST_SECOND * 2 if held else verdict.BUSIEST_SECOND // 2
        tries = 4 if self.quick else 14
        while held is None and rate >= 500:
            if step(rate, self.minute):
                held = rate
            else:
                failed, rate = rate, rate // 2
        while held is not None and tries > 0:
            rate = verdict.next_rate(held, failed, CEILING)
            if rate is None:
                break
            tries -= 1
            if step(rate, search_seconds):
                held = rate
            else:
                failed = rate
        # The search only found where to look. What counts is a minute.
        rate = held
        while rate is not None and rate > verdict.BUSIEST_SECOND and not step(rate, self.minute):
            rate = max(verdict.BUSIEST_SECOND, int(round(rate * 0.95, -2)))
        self.keep({'part': 'clients', 'searchSeconds': search_seconds, 'confirmSeconds': self.minute,
                   **verdict.capacity(steps, CEILING)})


def say(text):
    print(f"{time.strftime('%H:%M:%S')} {text}", flush=True)


def interrupted(*_):
    # Once is enough. What follows is the stopping, and nothing may cut that short.
    for number in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
        signal.signal(number, signal.SIG_IGN)
    raise KeyboardInterrupt


def parse():
    parser = argparse.ArgumentParser(prog='./measure-rfq.sh', formatter_class=argparse.RawDescriptionHelpFormatter,
                                     description='Parts, all of them if none is named:\n'
                                     + '\n'.join(f'  {name:<11} {text}' for name, text in PARTS.items()))
    parser.add_argument('parts', nargs='*', metavar='part')
    parser.add_argument('--quick', action='store_true', help='seconds instead of minutes. Not a measurement')
    parser.add_argument('--ticks', type=int, default=200_000, help='ticks a second from the vendor, 200,000 by default')
    options = parser.parse_args()
    unknown = [each for each in options.parts if each not in PARTS]
    if unknown:
        parser.error(f'no part "{unknown[0]}". There are: {", ".join(PARTS)}')
    options.parts = [each for each in PARTS if not options.parts or each in options.parts]
    return options


def main():
    options = parse()
    if os.environ.get('LOW_LATENCY') == '1':
        sys.exit('Only the normal mode is measured. Leave LOW_LATENCY out.')
    out = os.path.join('build', 'measure-rfq', time.strftime('%Y-%m-%d-%H%M%S'))
    os.makedirs(out)
    for number in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
        signal.signal(number, interrupted)
    measurement = Measurement(options, out)
    code, problem = 0, None
    try:
        measurement.run()
    except CannotMeasure as failure:
        code, problem = 1, str(failure)
    except KeyboardInterrupt:
        code, problem = 130, 'Stopped before the end'
    if code == 0 and not measurement.right:
        code, problem = 2, 'A request was not accounted for, or an answer was wrong. See below, and the logs'
    if measurement.results:
        summary = report.summary(measurement.results, problem)
        with open(os.path.join(out, 'summary.md'), 'w') as file:
            file.write(summary)
        print('\n' + summary)
        print(f'In {out}: summary.md, results.jsonl and logs')
    if problem:
        print(problem, file=sys.stderr)
    return code


if __name__ == '__main__':
    sys.exit(main())

"""python3 -B measure/test_measure.py: the parts that decide what a figure means, without a pipeline."""
import copy
import http.server
import json
import os
import signal
import subprocess
import sys
import tempfile
import threading
import time
import types
import unittest
from unittest import mock

import changes
import machine
import main
import pipeline
import report
import search
import verdict
from interrupts import Interrupts

TIMES = {'count': 600_000, 'p50': 120_000, 'p99': 300_000, 'p999': 500_000, 'max': 900_000, 'negative': 0}
NONE = {'count': 0, 'p50': 0, 'p99': 0, 'p999': 0, 'max': 0, 'negative': 0}
JOURNEY = {'marketToEngineNanos': 10, 'pricingNanos': 20, 'throttleNanos': 300, 'toServiceNanos': 40, 'shelfNanos': 5000,
           'answeringNanos': 6, 'flightNanos': 70, 'wholeNanos': 5446, 'withoutWaitsNanos': 146}


def phase(rate=10_000, seconds=60, **changed):
    due = rate * seconds
    answers = {**{each: 0 for each in report.STATUSES}, 'QUOTED': due, **changed.pop('answers', {})}
    return {
        'phase': 'steady', 'seconds': float(seconds), 'requestedPerSecond': float(rate), 'due': due, 'sent': due, 'notSent': 0,
        'answered': due, 'answers': answers, 'unanswered': 0, 'lost': 0, 'timeouts': 0, 'disconnected': 0, 'secondAttempts': 0,
        'unmatched': 0, 'wrong': 0, 'malformed': 0,
        'heavyClient': {'sent': 0, 'BUSY': 0}, 'roundTripFromTimetableNanos': TIMES, 'latenessNanos': TIMES,
        'busy': {'loadThread': 0.1, 'driverThread': 0.9, 'driverThreadWorking': 0.2, 'wholeProcess': 1.2},
        'vendorToClient': {tier: {'wholeNanos': TIMES, 'withoutWaitsNanos': TIMES, 'oneAnswer': JOURNEY} for tier in report.TIERS}
        | {'Unknown': {'wholeNanos': NONE, 'withoutWaitsNanos': NONE, 'oneAnswer': None}},
        'checks': {'right': 1, 'wrong': 0, 'outdated': 0, 'unknownQuote': 0, 'unknownEngine': 0, 'unknownRecord': 0, 'skipped': 0,
                   'unknown': 0, 'unknownShare': 0.0, 'wanted': True},
        'accountedFor': True, 'right': True, 'gaveWay': 'NOTHING', **changed,
    }


def step(rate=10_000, seconds=60, thread=0.2, driver=0.3, machine_busy=0.4, drops=None, others=0.1, complete=True, **changed):
    run = {
        'phase': phase(rate, seconds, **changed), 'rate': rate, 'sustainedSeconds': 60,
        'service': {'rfq-1': {'serviceWorkingNanos': thread * 1e9, 'driverWorkingNanos': driver * 1e9}},
        'used': {'machineBusy': machine_busy, 'udpDrops': sum((drops or {}).values()), 'otherProgramsProcessors': others,
                 'processes': {name: {'processors': 0.1, 'udpDrops': count} for name, count in (drops or {}).items()}},
        'accounting': {'complete': complete, 'instances': {}, 'lostOnTheWay': 0,
                       'simulator': {'due': 1, 'answered': 1, 'unanswered': 0, 'notSent': 0}},
    }
    return main.judged(run, run['phase'])


SLOW = {'roundTripFromTimetableNanos': {**TIMES, 'p99': 1_000_000}}


class Sustained(unittest.TestCase):
    def test_needs_every_answer_and_the_time(self):
        self.assertTrue(verdict.holds(phase()))
        self.assertTrue(verdict.holds(phase(answers={'NO_PRICE': 5, 'NO_MATCH': 7})), 'those are answers')
        self.assertTrue(verdict.holds(phase(roundTripFromTimetableNanos={**TIMES, 'p99': 999_999})))
        self.assertFalse(verdict.holds(phase(**SLOW)), 'under a millisecond, not at it')
        for label in ('notSent', 'unanswered', 'timeouts', 'lost', 'disconnected'):
            self.assertFalse(verdict.holds(phase(**{label: 1})), label)
        self.assertFalse(verdict.holds(phase(answers={'BUSY': 1})))
        self.assertFalse(verdict.holds(phase(answers={'NOT_READY': 1})))
        self.assertFalse(verdict.holds(phase(answered=1)))

    def test_needs_right_answers_and_complete_accounting(self):
        for label in ('wrong', 'unmatched', 'malformed'):
            self.assertFalse(verdict.holds(phase(**{label: 1})), label)
        self.assertFalse(verdict.holds(phase(checks={**phase()['checks'], 'wrong': 1})))
        self.assertFalse(verdict.holds(phase(right=False)))
        self.assertFalse(step(complete=False)['held'])
        self.assertEqual(['not accounted for on both sides'], step(complete=False)['whyNot'])
        self.assertIn('not known', step(complete=False)['gaveWay'])


class GaveWay(unittest.TestCase):
    def test_nothing_if_it_held_however_busy(self):
        self.assertIsNone(step(thread=0.99)['gaveWay'])

    def test_names_what_was_at_its_limit(self):
        self.assertEqual('service thread', step(thread=0.9, **SLOW)['gaveWay'])
        self.assertEqual("service's Media Driver", step(driver=0.9, **SLOW)['gaveWay'])
        self.assertEqual('machine', step(thread=0.9, machine_busy=0.95, **SLOW)['gaveWay'])
        self.assertEqual("service's UDP buffer", step(drops={'rfq-1': 3}, **SLOW)['gaveWay'])
        self.assertEqual("simulator's UDP buffer", step(drops={'rfq-1': 3, 'load': 1}, **SLOW)['gaveWay'])
        self.assertIn('no part', step(drops={'feed-handler': 47, 'rfq-1': 0}, **SLOW)['gaveWay'], 'not on the way of a request')
        self.assertIn('other programs', step(others=2, **SLOW)['gaveWay'])
        self.assertIn('no part', step(**SLOW)['gaveWay'])

    def test_the_simulator_comes_first(self):
        self.assertEqual('simulator', step(thread=0.99, gaveWay='SIMULATOR', **SLOW)['gaveWay'])
        busy = {'loadThread': 0.9, 'driverThread': 1, 'driverThreadWorking': 0.2}
        self.assertEqual('simulator', step(thread=0.99, busy=busy, **SLOW)['gaveWay'])

    def test_works_without_what_a_mac_does_not_say(self):
        run = step(**SLOW)
        run.update(used=None, service={'rfq-1': None})
        self.assertIn('no part', verdict.gave_way(run, 'rfq-1'))


def twice(rate):
    """Sustained."""
    return [step(rate), step(rate)]


class Capacity(unittest.TestCase):
    def test_counts_only_whole_minutes(self):
        found = verdict.capacity([*twice(10_000), step(40_000, 10), step(80_000, 10, thread=0.95, **SLOW), *twice(40_000)], 190_000)
        self.assertEqual((40_000, 20_000, False), (found['sustainedPerSecond'], found['clientsSupported'], found['lowerBound']))
        self.assertEqual(('service thread', 80_000), (found['gaveWayFirst'], found['firstThatFailedPerSecond']))
        self.assertEqual(10_000, verdict.capacity([*twice(10_000), step(40_000, 10), step(40_000, 10)], 190_000)['sustainedPerSecond'])

    def test_one_good_minute_is_not_enough(self):
        bad = step(20_000, thread=0.95, **SLOW)
        found = verdict.capacity([*twice(10_000), step(20_000), bad, bad], 190_000)
        self.assertEqual((10_000, 20_000, [1, 3]),
                         (found['sustainedPerSecond'], found['firstThatFailedPerSecond'], found['attemptsHeldOfTriedThere']))
        self.assertEqual((False, 'service thread'), (found['lowerBound'], found['gaveWayFirst']), 'the good one blames nobody')
        target = verdict.capacity([step(10_000), bad_target := step(10_000, **SLOW), bad_target], 190_000)
        self.assertEqual((None, False, [1, 3]), (target['sustainedPerSecond'], target['targetMet'], target['targetMinutesHeldOfTried']))

    def test_is_a_lower_bound_if_the_service_was_not_the_first(self):
        for limit in ({'gaveWay': 'SIMULATOR'}, {'machine_busy': 0.95}, {'others': 3}):
            self.assertTrue(verdict.capacity([*twice(10_000), step(20_000, **limit, **SLOW)], 190_000)['lowerBound'], limit)
        all_held = verdict.capacity(twice(190_000), 190_000)
        self.assertTrue(all_held['lowerBound'])
        self.assertIn('190,000', all_held['gaveWayFirst'])
        self.assertTrue(verdict.capacity([*twice(10_000), step(20_000, **SLOW)], 190_000)['lowerBound'], 'nobody knows why')

    def test_blames_the_service_only_if_it_was_the_service_each_time(self):
        full = step(20_000, thread=0.95, **SLOW)
        self.assertFalse(verdict.capacity([*twice(10_000), full, full], 190_000)['lowerBound'])
        found = verdict.capacity([*twice(10_000), full, step(20_000, machine_busy=0.95, **SLOW)], 190_000)
        self.assertEqual((True, 'machine', [0, 2]), (found['lowerBound'], found['gaveWayFirst'], found['attemptsHeldOfTriedThere']))

    def test_one_failure_among_three_minutes_is_chance(self):
        steps = [*twice(10_000), step(20_000), step(20_000, **SLOW), step(20_000), step(40_000, 10, thread=0.95, **SLOW)]
        found = verdict.capacity(steps, 190_000)
        self.assertEqual((20_000, 40_000, [2, 3]), (found['sustainedPerSecond'], found['firstThatFailedPerSecond'], found['minutesHeldOfTried']))

    def test_seconds_that_held_do_not_hide_minutes_that_did_not(self):
        bad = step(20_000, thread=0.95, **SLOW)
        steps = [*twice(10_000), step(20_000, 10), bad, bad, *twice(19_000)]
        self.assertEqual(20_000, verdict.capacity(steps, 190_000)['firstThatFailedPerSecond'])

    def test_says_so_if_the_target_is_missed(self):
        bad = step(10_000, thread=0.9, **SLOW)
        found = verdict.capacity([bad, bad, *twice(5_000)], 190_000)
        self.assertEqual((5_000, False), (found['sustainedPerSecond'], found['targetMet']))
        nothing = verdict.capacity([bad, bad], 190_000)
        self.assertEqual((None, 'service thread'), (nothing['clientsSupported'], nothing['gaveWayFirst']))

    def test_the_search_ends_close_to_the_limit(self):
        for limit in (11_000, 11_111, 37_000, 150_000, 189_000):
            held, failed, tries = 10_000, None, 0
            while (rate := verdict.next_rate(held, failed, 190_000)) is not None:
                self.assertTrue(held < rate and (failed is None or rate < failed), (held, rate, failed))
                held, failed = (rate, failed) if rate <= limit else (held, rate)
                tries += 1
            self.assertLess(tries, 14)
            self.assertLessEqual(held, limit)
            self.assertGreater(held, limit * 0.93)
        self.assertIsNone(verdict.next_rate(190_000, None, 190_000))


class Service:
    """Stands in for a run of the simulator. What carries so many a second, and which part is at its limit beyond that."""

    def __init__(self, sustains, for_seconds=None, gives_out=None, chance_failures=(), minute_holds=None):
        self.sustains = sustains
        self.for_seconds = for_seconds or sustains
        self.limit = gives_out or {'thread': 0.95}
        self.chance_failures = chance_failures
        #: Says of the n-th minute at a rate above what it sustains whether it holds all the same.
        self.minute_holds = minute_holds or (lambda rate, n: False)
        self.minutes = {}
        self.steps = []

    def attempt(self, rate, seconds, number):
        if len(self.steps) in self.chance_failures:
            found = step(rate, seconds, **SLOW)
        elif rate > (self.sustains if seconds == 60 else self.for_seconds) and not (seconds == 60 and self.lucky(rate)):
            found = step(rate, seconds, **self.limit, **SLOW)
        else:
            found = step(rate, seconds)
        self.steps.append({**found, 'attempt': number})
        return found['held']

    def lucky(self, rate):
        self.minutes[rate] = n = self.minutes.get(rate, 0) + 1
        return self.minute_holds(rate, n)

    def measured(self):
        confirmed = search.highest_rate(self.attempt, 190_000, 60, 10)
        found = verdict.capacity(self.steps, 190_000)
        assert confirmed == found['sustainedPerSecond'], (confirmed, found)
        return found


class Search(unittest.TestCase):
    def assertClose(self, limit, found):
        self.assertLessEqual(found['sustainedPerSecond'], limit)
        self.assertGreaterEqual(found['sustainedPerSecond'], limit * 0.94)
        self.assertEqual(found['sustainedPerSecond'] // 2, found['clientsSupported'])

    def test_one_chance_failure_changes_nothing_whenever_it_comes(self):
        undisturbed = Service(100_000)
        found = undisturbed.measured()
        self.assertClose(100_000, found)
        self.assertEqual((False, 'service thread', True), (found['lowerBound'], found['gaveWayFirst'], found['targetMet']))
        for at in range(len(undisturbed.steps)):
            service = Service(100_000, chance_failures=[at])
            again = service.measured()
            self.assertEqual(found['sustainedPerSecond'], again['sustainedPerSecond'], at)
            self.assertTrue(len(service.steps) >= len(undisturbed.steps), 'every attempt is kept')

    def test_a_failure_that_nobody_can_explain_makes_a_lower_bound(self):
        found = Service(100_000, gives_out={'thread': 0.4}).measured()
        self.assertClose(100_000, found)
        self.assertTrue(found['lowerBound'])
        self.assertIn('not known', found['gaveWayFirst'])

    def test_below_the_target_too_the_answer_is_what_held_for_a_minute(self):
        for limit in (9_000, 5_000, 1_000, 520):
            service = Service(limit)
            found = service.measured()
            self.assertClose(limit, found)
            self.assertEqual((False, False), (found['targetMet'], found['lowerBound']))
            self.assertEqual(2, sum(each['held'] and each['rate'] == found['sustainedPerSecond'] and each['phase']['seconds'] == 60
                                    for each in service.steps))

    def test_goes_down_when_the_minute_does_not_hold_and_not_too_far(self):
        for limit in (90_000, 60_000, 12_000, 10_000, 7_000, 2_000):
            service = Service(limit, for_seconds=100_000)
            self.assertClose(limit, service.measured())
            self.assertLess(len(service.steps), 60)

    def test_a_rate_that_holds_only_now_and_then_is_not_sustained(self):
        for which in (1, 2, 3):
            service = Service(20_000, for_seconds=100_000, minute_holds=lambda rate, n: n % 3 == which % 3)
            found = service.measured()
            self.assertEqual((20_000, 10_000, False), (found['sustainedPerSecond'], found['clientsSupported'], found['lowerBound']), which)
            self.assertEqual([2, 2], found['minutesHeldOfTried'])

    def test_the_first_minute_at_the_target_may_be_good_by_chance_too(self):
        found = Service(5_000, for_seconds=100_000, minute_holds=lambda rate, n: n == 1).measured()
        self.assertClose(5_000, found)
        self.assertEqual((False, [1, 3]), (found['targetMet'], found['targetMinutesHeldOfTried']))

    def test_ends_when_nothing_ever_holds(self):
        service = Service(0)
        found = service.measured()
        self.assertEqual((None, None, False, False),
                         (found['sustainedPerSecond'], found['clientsSupported'], found['targetMet'], found['lowerBound']))
        self.assertLess(len(service.steps), 20)
        self.assertGreaterEqual(min(each['rate'] for each in service.steps), search.LOWEST)

    def test_says_at_least_if_the_simulator_gives_out_first(self):
        found = Service(50_000, gives_out={'thread': 0.3, 'gaveWay': 'SIMULATOR'}).measured()
        self.assertClose(50_000, found)
        self.assertEqual((True, 'simulator'), (found['lowerBound'], found['gaveWayFirst']))

    def test_ends_at_the_most_that_may_be_asked_for(self):
        found = Service(10**9).measured()
        self.assertEqual((190_000, True, None), (found['sustainedPerSecond'], found['lowerBound'], found['firstThatFailedPerSecond']))


class Accounting(unittest.TestCase):
    zero = {'requestsReceived': 0, 'requestsUnreadable': 0, 'answersDropped': 0, 'answeredQuoted': 0, 'answeredBusy': 0}

    def test_both_sides_must_agree(self):
        before = {'rfq-1': {**self.zero, 'requestsReceived': 5, 'answeredQuoted': 5}, 'rfq-2': self.zero}
        after = {'rfq-1': {**self.zero, 'requestsReceived': 600_005, 'answeredQuoted': 600_000, 'answeredBusy': 5}, 'rfq-2': self.zero}
        self.assertTrue(verdict.accounting([phase()], before, after, ('rfq-1', 'rfq-2'))['complete'])

        found = verdict.accounting([phase(secondAttempts=2)], before, after, ('rfq-1', 'rfq-2'))
        self.assertEqual((2, False), (found['lostOnTheWay'], found['complete']))
        after['rfq-1']['answeredBusy'] = 4
        self.assertFalse(verdict.accounting([phase()], before, after, ('rfq-1', 'rfq-2'))['instances']['rfq-1']['adds up'])

    def test_the_parts_of_an_answer(self):
        self.assertTrue(verdict.adds_up(JOURNEY))
        self.assertFalse(verdict.adds_up({**JOURNEY, 'flightNanos': 71}))


class Report(unittest.TestCase):
    def results(self):
        info = {'part': 'machine', 'trial': False, 'ticksPerSecond': 200_000, 'processor': 'P', 'cores': 8, 'processors': 16,
                'memoryGB': 32, 'system': 'Linux 7', 'java': '25', 'governor': None, 'largestUdpReceiveBuffer': None}
        before = {'loadAverage': [1, 1, 1], 'otherProgramsProcessors': 0.2, 'otherProgramsByKind': {'browser': 0.2}}
        bad = step(20_000, 10, thread=0.9, unanswered=3, answered=199_997, **SLOW)
        return [info, {'part': 'busiest', 'before': before, **step()}, {'part': 'step', 'before': before, **step()},
                {'part': 'step', 'before': before, **bad},
                {'part': 'clients', 'searchSeconds': 10, 'confirmSeconds': 60, 'attemptsEach': 3, **verdict.capacity([step(), step(), bad], 190_000)}]

    def test_leaves_no_bad_figure_out(self):
        text = report.summary(self.results())
        self.assertIn('**One instance sustains 10,000 requests a second (held in 2 of 2 minutes), so it supports 5,000 clients.**', text)
        self.assertIn('no: 3 without an answer, p99 1.00 ms', text)
        self.assertIn('service thread, at 20,000 a second, held in 0 of 1 attempts', text)
        self.assertIn('is met (held in 2 of 2 minutes)', text)
        self.assertIn('Sustained means that 2 runs of 60 s out of at most 3 had every request answered rightly', text)
        self.assertNotIn('TRIAL', text)

    def test_says_when_it_is_only_a_lower_bound_or_not_quiet_or_a_trial(self):
        results = copy.deepcopy(self.results())
        results[0]['trial'] = True
        results[-1].update(lowerBound=True, minutesHeldOfTried=[2, 3])
        results[2]['used']['otherProgramsProcessors'] = 3
        text = report.summary(results, 'Stopped before the end')
        for wanted in ('NOT A MEASUREMENT', 'at least 10,000', 'A lower bound', '(held in 2 of 3 minutes)', 'Not quiet:** other programs used up to 3', 'Stopped before the end'):
            self.assertIn(wanted, text)

    def test_says_how_many_prices_could_not_be_checked(self):
        checks = {**phase()['checks'], 'right': 999, 'unknown': 1, 'unknownQuote': 1, 'unknownShare': 0.001}
        self.assertIn('1 of 1,000 prices, 0.100%', report.checked(checks))
        self.assertIn('So not every price', report.checked(checks))
        self.assertIn('Every price was checked', report.checked(phase()['checks']))

    def test_outdated_prices_are_among_the_right_ones(self):
        text = report.checked({**phase()['checks'], 'right': 600_000, 'outdated': 1_200})
        self.assertIn('600,000 right, **0 wrong**. 1,200 of the right ones are from a quote that a newer one had replaced.', text)

    def test_the_engines_last_column_says_whether_the_load_was_there(self):
        state = {'state': '10,000 requests a second', 'engine': {}, 'feedHandler': {}, 'tickToQuote': None, 'feedToEngine': None, 'used': None}
        accounting = verdict.accounting([phase()], {'rfq-1': Accounting.zero}, {'rfq-1': {
            **Accounting.zero, 'requestsReceived': 600_000, 'answeredQuoted': 600_000}}, ('rfq-1',))
        text = lambda load: report.engine({'states': [{**state, 'load': {**load, 'accounting': accounting}}], 'lostTimingRecords': 0})
        self.assertIn('600,000 of 600,000 answered', text(step()))
        self.assertIn('It held.', text(step()))
        self.assertIn('So the last column is not what it says', text(step(unanswered=300_000, answered=300_000)))

    def test_says_what_makes_the_times_doubtful(self):
        journeys = {tier: {'wholeNanos': {**TIMES, 'count': 100}, 'withoutWaitsNanos': TIMES, 'oneAnswer': None}
                    for tier in (*report.TIERS, 'Unknown')}
        sure = phase(answers={'QUOTED': 500}, vendorToClient={**journeys, 'Unknown': {'wholeNanos': NONE, 'withoutWaitsNanos': NONE}})
        sure['answers']['QUOTED'] = 400
        self.assertEqual('', report.doubts(sure))
        journeys['Gold'] = {**journeys['Gold'], 'withoutWaitsNanos': {**TIMES, 'negative': 3}}
        text = report.doubts(phase(answers={'QUOTED': 507}, vendorToClient=journeys))
        for wanted in ('100 answers from a tier', '7 quoted answers without', '3 times below 0'):
            self.assertIn(wanted, text)

    def test_unfinished_search_still_shows_its_steps(self):
        self.assertIn('not finished', report.summary(self.results()[:-1]))


class Pipeline(unittest.TestCase):
    def test_takes_the_commands_of_run_sh(self):
        found = pipeline.Pipeline.__new__(pipeline.Pipeline)
        found.state = 'build/elsewhere'
        found.commands = found.commands_of_run_sh(1234)
        self.assertEqual('vendor', list(found.commands)[-1], 'it must start last')
        self.assertEqual('1234', found.commands['vendor'][-1])
        self.assertEqual('build/elsewhere', found.commands['control'][-1])
        self.assertTrue({'rfq-1', 'rfq-2', 'gateway', 'engine', 'feed-handler', 'observation'} < set(found.commands))
        for name, command in found.commands.items():
            self.assertTrue(any(part.startswith('-Xmx') for part in command), f'{name} must say how much memory it takes')
        load = found.java('load', '512m', 'org.starquake.rfqload.RfqLoadMain', 'rate=1')
        self.assertEqual(['org.starquake.rfqload.RfqLoadMain', 'rate=1'], load[-2:])
        self.assertIn('-Xmx512m', load)
        self.assertTrue(any(part.endswith('-load') and part.startswith('-Duser.name=xp-') for part in load))
        self.assertFalse(any('engine' in part for part in load))

    def test_a_restarted_instance_has_no_rate_across_the_restart(self):
        found = pipeline.Pipeline.__new__(pipeline.Pipeline)
        message = lambda at, total: {'time': at, 'processes': {'rfq-1': {'heard': at, 'counters': {'requestsReceived': total}}}}
        found.messages = [message(10, 100), message(11, 300), message(12, 500)]
        self.assertEqual({'requestsReceived': 200}, found.rates('rfq-1', 10, 12))
        self.assertIsNone(found.rates('rfq-1', 11.5, 12), 'one message is not a rate')
        self.assertIsNone(found.rates('rfq-2', 10, 12))


class Stopping(unittest.TestCase):
    """Whenever a signal comes, nothing that was started stays."""

    def setUp(self):
        self.before = {number: signal.getsignal(number) for number in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP)}
        self.interrupts = Interrupts()
        self.interrupts.listen()
        self.directory = tempfile.TemporaryDirectory()

    def tearDown(self):
        for number, handler in self.before.items():
            signal.signal(number, handler)
        self.directory.cleanup()

    def pipeline(self):
        found = pipeline.Pipeline.__new__(pipeline.Pipeline)
        found.interrupts, found.lock, found.running, found.stopping = self.interrupts, threading.Lock(), {}, False
        found.logs = found.out = self.directory.name
        found.state = os.path.join(self.directory.name, 'state')
        found.prefix = 'aeron-no-such-run-'
        found.commands = {}
        found.sampler = types.SimpleNamespace(stopped=threading.Event(), peak_memory={'totalMB': 1})
        return found

    def test_a_signal_while_a_process_is_started_does_not_lose_it(self):
        ours = self.pipeline()
        real = subprocess.Popen

        def interrupted(*arguments, **options):
            process = real(*arguments, **options)
            os.kill(os.getpid(), signal.SIGTERM)
            time.sleep(0.01)
            return process
        with mock.patch.object(subprocess, 'Popen', interrupted), self.assertRaises(KeyboardInterrupt):
            ours.start('sleeper', ['sleep', '60'])
        process = ours.running['sleeper']
        ours.stop()
        self.assertIsNotNone(process.poll())

    def test_stops_also_those_that_do_not_listen_whatever_comes_meanwhile(self):
        ours = self.pipeline()
        os.mkdir(ours.state)
        deaf = ours.start('deaf', [sys.executable, '-c', 'import signal, time; signal.signal(15, signal.SIG_IGN); print(1, flush=True); time.sleep(60)'],
                          stdout=subprocess.PIPE)
        deaf.stdout.readline()
        measurement = main.Measurement(types.SimpleNamespace(quick=True, ticks=1, parts=[]), self.directory.name, self.interrupts)
        ours.start_base = lambda: None
        measurement.sleep = lambda *_: (_ for _ in ()).throw(pipeline.CannotMeasure('a failure'))
        # While it waits for the one that does not listen.
        threading.Timer(0.2, os.kill, (os.getpid(), signal.SIGINT)).start()
        with mock.patch.object(main, 'Pipeline', lambda *_: ours), mock.patch.object(main.machine, 'describe', dict), \
                mock.patch.object(pipeline, 'PATIENCE_SECONDS', 0.6), self.assertRaises(pipeline.CannotMeasure):
            measurement.run()
        self.assertIsNotNone(deaf.poll())
        deaf.stdout.close()
        self.assertFalse(os.path.exists(ours.state))

    def test_stops_before_it_writes(self):
        ours = self.pipeline()
        ours.start_base = ours.start_rfq = lambda: None
        ours.start('sleeper', ['sleep', '60'])
        process = ours.running['sleeper']
        measurement = main.Measurement(types.SimpleNamespace(quick=True, ticks=1, parts=[]), self.directory.name, self.interrupts)
        measurement.sleep = measurement.start_rfq = lambda *_: None

        def full(result):
            if result['part'] == 'memory':
                raise OSError('No space left on device')
        measurement.keep = full
        with mock.patch.object(main, 'Pipeline', lambda *_: ours), mock.patch.object(main.machine, 'describe', dict), \
                self.assertRaises(OSError):
            measurement.run()
        self.assertIsNotNone(process.poll())

    def test_starts_nothing_once_it_stops(self):
        ours = self.pipeline()
        ours.stop()
        with self.assertRaises(pipeline.CannotMeasure):
            ours.start('late', ['sleep', '60'])
        self.assertEqual({}, ours.running)


class Machine(unittest.TestCase):
    def test_counts_programs_that_start_after_a_look(self):
        known = {1: ('old', 50.0), 2: ('gone', 70.0)}
        self.assertEqual(50.0, machine.time_before(known, 1, 51.0))
        self.assertEqual(0, machine.time_before(known, 2, 0.5), 'another one with its number')
        self.assertEqual(0, machine.time_before(known, 3, 0.5))

    def test_counts_programs_by_kind_and_never_by_name(self):
        self.assertEqual(['java', 'browser', 'script', 'other'],
                         [machine.kind(each) for each in ('java', 'Google Chrome He', 'node', 'somethingPrivate')])
        found = machine.quiet_check([], seconds=0.2)
        known = {label for label, _ in machine.KINDS} | {'other'}
        self.assertLessEqual(set(found['otherProgramsByKind']), known)

    def test_describes_the_machine_without_a_name_or_a_path(self):
        text = json.dumps(machine.describe())
        self.assertNotIn(os.path.expanduser('~'), text)
        self.assertNotIn(os.uname().nodename, text)


class Changes(unittest.TestCase):
    def test_changes_so_many_clients_a_second_each_on_top_of_its_last_revision(self):
        revisions = {}
        wrong = []
        lock = threading.Lock()

        class Service(http.server.BaseHTTPRequestHandler):
            protocol_version = 'HTTP/1.1'

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
                change, = body['changes']
                with lock:
                    if change['basedOnRevision'] != revisions.get(change['id'], 7):
                        wrong.append(change)
                    revisions[change['id']] = revision = len(revisions) + 1000 + change['basedOnRevision']
                answer = json.dumps({'revision': revision}).encode()
                self.send_response(200)
                self.send_header('Content-Length', str(len(answer)))
                self.end_headers()
                self.wfile.write(answer)

            def log_message(self, *_):
                pass

        server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Service)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        port, changes.CONTROL_PORT = changes.CONTROL_PORT, server.server_port
        try:
            changer = changes.Changer(100)
            general = {'enabled': True, 'markupTicks': 0, 'skewTicks': 0, 'minSpreadTicks': 1, 'maxAmount': 1}
            changer.records = {each: {'id': each, 'revision': 7, 'maxRequestsPerSecond': 50, 'general': general, 'pairs': {}}
                               for each in range(1, changes.CLIENTS + 1)}
            changer.start()
            time.sleep(1.5)
            changer.stop()
        finally:
            changes.CONTROL_PORT = port
            server.shutdown()
            server.server_close()
        self.assertEqual([], wrong)
        self.assertEqual([], changer.refused)
        self.assertAlmostEqual(100, changer.result()['acceptedPerSecond'], delta=8)
        self.assertLessEqual({1, 2, 3, 4}, set(revisions), 'the busiest clients too')
        self.assertGreater(len(revisions), 100)


if __name__ == '__main__':
    unittest.main()

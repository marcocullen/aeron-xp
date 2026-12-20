"""python3 -B measure/test_measure.py: the parts that decide what a figure means, without a pipeline."""
import copy
import http.server
import json
import os
import threading
import time
import unittest

import changes
import machine
import pipeline
import report
import verdict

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
        'heavyClient': {'sent': 0, 'BUSY': 0}, 'roundTripFromTimetableNanos': TIMES, 'latenessNanos': TIMES,
        'busy': {'loadThread': 0.1, 'driverThread': 0.9, 'driverThreadWorking': 0.2, 'wholeProcess': 1.2},
        'vendorToClient': {tier: {'wholeNanos': TIMES, 'withoutWaitsNanos': TIMES, 'oneAnswer': JOURNEY} for tier in report.TIERS}
        | {'Unknown': {'wholeNanos': NONE, 'withoutWaitsNanos': NONE, 'oneAnswer': None}},
        'checks': {'right': 1, 'wrong': 0, 'outdated': 0, 'unknownQuote': 0, 'unknownEngine': 0, 'unknownRecord': 0, 'skipped': 0,
                   'unknown': 0, 'unknownShare': 0.0, 'wanted': True},
        'accountedFor': True, 'right': True, 'gaveWay': 'NOTHING', **changed,
    }


def step(rate=10_000, seconds=60, thread=0.2, driver=0.3, machine_busy=0.4, drops=0, others=0.1, **changed):
    run = {
        'phase': phase(rate, seconds, **changed), 'rate': rate, 'sustainedSeconds': 60,
        'service': {'rfq-1': {'serviceWorkingNanos': thread * 1e9, 'driverWorkingNanos': driver * 1e9}},
        'used': {'machineBusy': machine_busy, 'udpDrops': drops, 'otherProgramsProcessors': others, 'processes': {}},
    }
    run.update(held=verdict.holds(run['phase']), whyNot=verdict.why_not(run['phase']), gaveWay=verdict.gave_way(run, 'rfq-1'))
    return run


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


class GaveWay(unittest.TestCase):
    def test_nothing_if_it_held_however_busy(self):
        self.assertIsNone(step(thread=0.99)['gaveWay'])

    def test_names_what_was_at_its_limit(self):
        self.assertEqual('service thread', step(thread=0.9, **SLOW)['gaveWay'])
        self.assertEqual("service's Media Driver", step(driver=0.9, **SLOW)['gaveWay'])
        self.assertEqual('machine', step(thread=0.9, machine_busy=0.95, **SLOW)['gaveWay'])
        self.assertEqual('a UDP buffer', step(drops=3, **SLOW)['gaveWay'])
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


class Capacity(unittest.TestCase):
    def test_counts_only_a_whole_minute(self):
        found = verdict.capacity([step(10_000), step(40_000, 10), step(80_000, 10, thread=0.95, **SLOW), step(40_000)], 190_000)
        self.assertEqual((40_000, 20_000, False), (found['sustainedPerSecond'], found['clientsSupported'], found['lowerBound']))
        self.assertEqual(('service thread', 80_000), (found['gaveWayFirst'], found['firstThatFailedPerSecond']))
        self.assertEqual(10_000, verdict.capacity([step(10_000), step(40_000, 10)], 190_000)['sustainedPerSecond'])

    def test_is_a_lower_bound_if_the_service_was_not_the_first(self):
        for limit in ({'gaveWay': 'SIMULATOR'}, {'machine_busy': 0.95}, {'others': 3}):
            self.assertTrue(verdict.capacity([step(10_000), step(20_000, **limit, **SLOW)], 190_000)['lowerBound'], limit)
        all_held = verdict.capacity([step(190_000)], 190_000)
        self.assertTrue(all_held['lowerBound'])
        self.assertIn('190000', all_held['gaveWayFirst'])

    def test_says_so_if_the_target_is_missed(self):
        found = verdict.capacity([step(10_000, thread=0.9, **SLOW), step(5_000)], 190_000)
        self.assertEqual((5_000, False), (found['sustainedPerSecond'], found['targetMet']))
        nothing = verdict.capacity([step(10_000, thread=0.9, **SLOW)], 190_000)
        self.assertEqual((None, 'service thread'), (nothing['clientsSupported'], nothing['gaveWayFirst']))

    def test_the_search_ends_close_to_the_limit(self):
        for limit in (11_000, 37_000, 150_000, 189_000):
            held, failed, tries = 10_000, None, 0
            while (rate := verdict.next_rate(held, failed, 190_000)) is not None:
                self.assertTrue(held < rate and (failed is None or rate < failed), (held, rate, failed))
                held, failed = (rate, failed) if rate <= limit else (held, rate)
                tries += 1
            self.assertLess(tries, 14)
            self.assertLessEqual(held, limit)
            self.assertGreater(held, limit * 0.93)
        self.assertIsNone(verdict.next_rate(190_000, None, 190_000))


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
                {'part': 'clients', 'searchSeconds': 10, 'confirmSeconds': 60, **verdict.capacity([step(), bad], 190_000)}]

    def test_leaves_no_bad_figure_out(self):
        text = report.summary(self.results())
        self.assertIn('**One instance sustains 10,000 requests a second, so it supports 5,000 clients.**', text)
        self.assertIn('no: 3 without an answer, p99 1.00 ms', text)
        self.assertIn('service thread, at 20,000 a second', text)
        self.assertNotIn('TRIAL', text)

    def test_says_when_it_is_only_a_lower_bound_or_not_quiet_or_a_trial(self):
        results = copy.deepcopy(self.results())
        results[0]['trial'] = True
        results[-1]['lowerBound'] = True
        results[2]['used']['otherProgramsProcessors'] = 3
        text = report.summary(results, 'Stopped before the end')
        for wanted in ('NOT A MEASUREMENT', 'at least 10,000', 'A lower bound', 'Not quiet:** other programs used up to 3', 'Stopped before the end'):
            self.assertIn(wanted, text)

    def test_says_how_many_prices_could_not_be_checked(self):
        checks = {**phase()['checks'], 'right': 999, 'unknown': 1, 'unknownQuote': 1, 'unknownShare': 0.001}
        self.assertIn('1 of 1,000 prices, 0.100%', report.checked(checks))
        self.assertIn('So not every price', report.checked(checks))
        self.assertIn('Every price was checked', report.checked(phase()['checks']))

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


class Machine(unittest.TestCase):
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

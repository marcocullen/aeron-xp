"""Changes what the desk has set for clients, through the control service's own HTTP, as its page does."""
import http.client
import json
import random
import threading
import time

from pipeline import CONTROL_PORT, CannotMeasure

HEADERS = {
    'Host': f'localhost:{CONTROL_PORT}', 'Origin': f'http://localhost:{CONTROL_PORT}', 'Content-Type': 'application/json',
}
CLIENTS = 5_000
THREADS = 4


class Control:
    """One connection to the control service."""

    def __init__(self):
        self.connection = http.client.HTTPConnection('127.0.0.1', CONTROL_PORT, timeout=10)

    def ask(self, method, path, body=None):
        self.connection.request(method, path, None if body is None else json.dumps(body), HEADERS)
        answer = self.connection.getresponse()
        return answer.status, json.loads(answer.read())

    def clients(self, ids):
        """Their records as the control service has them now, by id."""
        found = {}
        for at in range(0, len(ids), 50):
            status, answer = self.ask('GET', '/clients?ids=' + ','.join(map(str, ids[at:at + 50])))
            if status != 200:
                raise CannotMeasure(f'The control service answered {status} when asked for clients')
            found.update({each['id']: each for each in answer['clients']})
        return found


def as_change(client, revision, random_):
    """A complete record with another overlay. Never one that stops a client, as then there would be no price to check."""
    general = {**client['general'], 'markupTicks': random_.randint(-5, 30), 'skewTicks': random_.randint(-20, 20),
               'minSpreadTicks': random_.choice([1, 1, 5, 25])}
    pairs = {}
    if random_.random() < 0.3:
        pairs['EURUSD'] = {**general, 'markupTicks': random_.randint(-5, 30)}
    return {'id': client['id'], 'basedOnRevision': revision,
            'client': {'maxRequestsPerSecond': client['maxRequestsPerSecond'], 'general': general, 'pairs': pairs}}


class Changer:
    """So many clients a second, evenly, each in a request of its own. The four busiest clients every second, so that many
    answers fall close to a change. The rest in turn."""

    def __init__(self, per_second, seed=1):
        self.per_second = per_second
        everyone = list(range(5, CLIENTS + 1))
        random.Random(seed).shuffle(everyone)
        self.turns = [[1 + index, *everyone[index::THREADS]] for index in range(THREADS)]
        self.stopped = threading.Event()
        self.accepted = 0
        self.refused = []
        self.took = []
        self.lock = threading.Lock()
        self.threads = []
        self.records = {}
        self.started = self.ended = None

    def prepare(self):
        self.records = Control().clients(list(range(1, CLIENTS + 1)))

    def start(self):
        self.started = time.time()
        self.threads = [threading.Thread(target=self.work, args=(index,), daemon=True) for index in range(THREADS)]
        for thread in self.threads:
            thread.start()

    def work(self, index):
        random_ = random.Random(index)
        control = Control()
        busiest, *others = self.turns[index]
        interval = THREADS / self.per_second
        revisions = {}
        done = 0
        next_at = time.time() + index / self.per_second
        while not self.stopped.is_set():
            # A timetable, so that a slow answer does not lower the rate.
            time.sleep(max(0, next_at - time.time()))
            next_at += interval
            client_id = busiest if done % max(1, self.per_second // THREADS) == 0 else others[done % len(others)]
            done += 1
            client = self.records[client_id]
            began = time.time()
            try:
                status, answer = control.ask('POST', '/clients/changes', {
                    'changes': [as_change(client, revisions.get(client_id, client['revision']), random_)]})
            except (OSError, http.client.HTTPException) as problem:
                status, answer = 0, type(problem).__name__
                control.connection.close()
                control = Control()
            with self.lock:
                self.took.append(time.time() - began)
                if status == 200:
                    self.accepted += 1
                    revisions[client_id] = answer['revision']
                else:
                    self.refused.append(f'{status} {json.dumps(answer)[:200]}')
        control.connection.close()

    def stop(self):
        self.ended = self.ended or time.time()
        self.stopped.set()
        for thread in self.threads:
            thread.join()

    def put_back(self):
        """What was set before, for everything that is measured after this."""
        control = Control()
        now = control.clients(list(self.records))
        changes = [{'id': each, 'basedOnRevision': now[each]['revision'],
                    'client': {key: old[key] for key in ('maxRequestsPerSecond', 'general', 'pairs')}}
                   for each, old in self.records.items() if old['revision'] != now[each]['revision']]
        for at in range(0, len(changes), 500):
            status, answer = control.ask('POST', '/clients/changes', {'changes': changes[at:at + 500]})
            if status != 200:
                raise CannotMeasure(f'Could not put the clients back: {status} {json.dumps(answer)[:200]}')

    def result(self):
        took = sorted(self.took) or [0]
        return {
            'wantedPerSecond': self.per_second, 'accepted': self.accepted,
            'acceptedPerSecond': round(self.accepted / (self.ended - self.started), 1),
            'refused': len(self.refused), 'refusedExamples': self.refused[:3],
            'httpMillis': {'p50': round(took[len(took) // 2] * 1000, 2), 'p99': round(took[int(len(took) * 0.99)] * 1000, 2),
                           'max': round(took[-1] * 1000, 2)},
        }

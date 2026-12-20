"""The pipeline of run.sh, started, watched and stopped from here."""
import contextlib
import glob
import http.client
import json
import os
import re
import shutil
import signal
import socket
import subprocess
import threading
import time

from machine import SHARED, Sampler

UDP_PORTS = [40001, 40002, 40004, 40010, 40020, 40021, 40023, 40031, 40032, 40041, 40042]
CONTROL_PORT, DASHBOARD_PORT, RFQ_PORT = 8081, 8082, 8083
TIERS_CHANNEL = 'aeron:udp?endpoint=localhost:0|control=localhost:40004|control-mode=dynamic'
CONFIG_CHANNEL = 'aeron:udp?endpoint=localhost:0|control=localhost:40020|control-mode=dynamic'
INSTANCES = ('rfq-1', 'rfq-2')


class CannotMeasure(Exception):
    """Something that has to be put right first. The text is for people."""


def ports_taken():
    """A running pipeline holds these, and so may any other program."""
    taken = []
    for family, ports in ((socket.SOCK_DGRAM, UDP_PORTS), (socket.SOCK_STREAM, [CONTROL_PORT, DASHBOARD_PORT, RFQ_PORT])):
        for port in ports:
            with socket.socket(socket.AF_INET, family) as probe:
                if family == socket.SOCK_STREAM:
                    # Those of our own last run linger for a minute, which is no reason to refuse.
                    probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                try:
                    probe.bind(('127.0.0.1', port))
                except OSError:
                    taken.append(port)
    return taken


class Pipeline:
    def __init__(self, ticks, out, interrupts):
        self.interrupts = interrupts
        taken = ports_taken()
        if taken:
            raise CannotMeasure(f'Ports {", ".join(map(str, taken))} are taken. Is a pipeline running already? Stop it first.')
        self.out = out
        self.logs = os.path.join(out, 'logs')
        os.makedirs(self.logs)
        self.state = os.path.join(out, 'state')
        self.commands = self.commands_of_run_sh(ticks)
        # Each process has a Media Driver directory that starts with this. Nobody else's does.
        own_name = next(part for part in self.commands['engine'] if part.startswith('-Duser.name='))
        self.run_name = own_name.split('=')[1].removesuffix('-engine')
        self.prefix = f'aeron-{self.run_name}-'
        self.running = {}
        self.lock = threading.Lock()
        self.messages = []
        self.sampler = Sampler(self)
        self.stopping = False

    def commands_of_run_sh(self, ticks):
        environment = {**os.environ, 'LIST': '1', 'STATE_DIR': self.state}
        for name in ('LOW_LATENCY', 'DASHBOARD_PORT', 'CONTROL_PORT', 'RFQ_PORT'):
            environment.pop(name, None)
        listed = subprocess.run(['./run.sh', str(ticks)], env=environment, capture_output=True, text=True, check=True).stdout
        return {name: command for name, *command in (line.split('\t') for line in listed.splitlines())}

    # --- Processes

    @contextlib.contextmanager
    def locked(self):
        """Changes what is running, all of it or nothing: a signal waits until it is done."""
        with self.interrupts.postponed(), self.lock:
            yield

    def start(self, name, command=None, **options):
        command = command or self.commands[name]
        if 'stdout' not in options:
            with open(os.path.join(self.logs, name + '.log'), 'a') as log:
                return self.start(name, command, stdout=log, **options)
        with self.locked():
            # Another thread may come late, and nobody would stop what it starts.
            if self.stopping:
                raise CannotMeasure(f'{name} was not started, as everything is being stopped')
            # In a session of its own, or Ctrl-C would stop it before we have taken our leave of it.
            process = self.running[name] = subprocess.Popen(
                command, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL, start_new_session=True,
                env={**os.environ, 'LOW_LATENCY': '0'}, **options)
        return process

    def java(self, name, heap, *arguments):
        """A command like those of run.sh, for another main class."""
        command = []
        for part in self.commands['engine']:
            if part.startswith('org.starquake.'):
                break
            command.append(re.sub(r'^-Xm([sx]).*', rf'-Xm\g<1>{heap}', part).replace('-engine', f'-{name}')
                           if part.startswith('-') else part)
        return command + list(arguments)

    def pids(self):
        with self.locked():
            return {name: process.pid for name, process in self.running.items() if process.poll() is None}

    def check_alive(self):
        """Only the pipeline's own must live. A simulator ends by itself."""
        for name, process in list(self.running.items()):
            if name in self.commands and process.poll() is not None:
                raise CannotMeasure(f'{name} has stopped with code {process.returncode}. See {self.logs}/{name}.log')

    def start_base(self):
        """Everything but the RFQ processes. The vendor last, as run.sh does."""
        for name in self.commands:
            if name not in (*INSTANCES, 'gateway', 'vendor'):
                self.start(name)
        self.sampler.start()
        time.sleep(3)
        self.check_alive()
        self.start('vendor')
        threading.Thread(target=self.listen, name='events', daemon=True).start()
        self.await_that('the engine to price', lambda: (self.counters('engine-1') or {}).get('booksTaken', 0) > 0, 30)

    def start_rfq(self):
        for name in (*INSTANCES, 'gateway'):
            self.start(name)
        self.await_that('both instances to know every client', lambda: all(self.is_ready(name) for name in INSTANCES), 40)

    def streams(self):
        """How many streams the instances' Media Drivers hold buffers for."""
        return sum(len(glob.glob(os.path.join(SHARED, f'{self.prefix}{name}-*', '**', '*.logbuffer'), recursive=True))
                   for name in INSTANCES)

    def await_goodbye(self, streams):
        """Until the instances have let go of the last simulator's connections, some 10 s after it has gone. Their driver
        gives back hundreds of megabytes then, which holds everybody up for over 10 ms, and is not the next run's doing."""
        self.await_that('the last connections to be closed', lambda: self.streams() <= streams, 40)

    def is_ready(self, name):
        process = self.heard(name)
        return process is not None and process['silentMillis'] < 2000 and process['counters'].get('ready', 0) > 0

    def forget(self, name):
        """Stops one process, and waits until it is gone."""
        process = self.running.get(name)
        if process is not None:
            # Still noted as running until it is gone, or a signal now would leave it behind.
            end([process])
            with self.locked():
                self.running.pop(name, None)

    def kill(self, name):
        process = self.running[name]
        process.send_signal(signal.SIGKILL)
        process.wait()
        with self.locked():
            self.running.pop(name)
        self.remove_buffers(name)

    def remove_buffers(self, name=''):
        for path in glob.glob(os.path.join(SHARED, f'{self.prefix}{name}*')):
            shutil.rmtree(path, ignore_errors=True)

    def stop(self):
        self.sampler.stopped.set()
        with self.locked():
            self.stopping = True
            processes = list(self.running.values())
        end(processes)
        self.remove_buffers()
        shutil.rmtree(self.state, ignore_errors=True)

    def await_that(self, what, condition, seconds):
        give_up = time.time() + seconds
        while not condition():
            self.check_alive()
            if time.time() > give_up:
                raise CannotMeasure(f'Waited {seconds} s for {what}. See {self.logs}')
            time.sleep(0.1)

    # --- What the observation service says

    def listen(self):
        while not self.stopping:
            try:
                connection = http.client.HTTPConnection('127.0.0.1', DASHBOARD_PORT, timeout=5)
                connection.request('GET', '/events')
                for line in connection.getresponse():
                    if line.startswith(b'data: '):
                        self.messages.append(slim(json.loads(line[6:])))
                    if self.stopping:
                        return
            except (OSError, ValueError, http.client.HTTPException):
                time.sleep(0.3)

    def heard(self, name):
        return self.messages[-1]['processes'].get(name) if self.messages else None

    def counters(self, name):
        process = self.heard(name)
        return process and process['counters']

    def counters_after(self, moment):
        """The counters of each process as of after this time, once all that can have been heard."""
        def is_heard():
            return self.messages and all(each['heard'] > moment for name, each in self.messages[-1]['processes'].items()
                                         if name.rsplit('-', 1)[0] in ('rfq', 'engine', 'feed-handler') and name in alive)
        alive = {'engine-1', 'feed-handler-1', *(name for name in INSTANCES if name in self.pids())}
        self.await_that('the counters', is_heard, 15)
        return {name: dict(each['counters'], lostRecords=each['lostRecords'])
                for name, each in self.messages[-1]['processes'].items()}

    def rates(self, name, start, end):
        """Each counter of a process a second, between two times. None if it was not heard twice."""
        heard = [each['processes'][name] for each in self.messages if name in each['processes']]
        heard = [each for each in heard if start <= each['heard'] <= end]
        if len(heard) < 2 or heard[-1]['heard'] - heard[0]['heard'] < 0.5:
            return None
        first, last = heard[0], heard[-1]
        took = last['heard'] - first['heard']
        return {label: (total - first['counters'].get(label, 0)) / took for label, total in last['counters'].items()}

    def stage(self, name, key, start, end):
        """Percentiles of a stage in the median second. Those of a longer time cannot be had from those of seconds."""
        seconds = [each['stages'].get(f'{name}|{key}') for each in self.messages if start <= each['time'] <= end]
        seconds = [each for each in seconds if each and each['count'] > 0]
        if not seconds:
            return None
        middle = {each: sorted(second[each] for second in seconds)[len(seconds) // 2] for each in ('p50', 'p99', 'p999')}
        return {**middle, 'max': max(second['max'] for second in seconds), 'seconds': len(seconds)}


def slim(message):
    """Without the histograms, or an hour of them would fill the memory."""
    sent = message['time'] / 1000
    return {
        'time': sent,
        'processes': {each['name']: {**each, 'heard': sent - each['silentMillis'] / 1000} for each in message['processes']},
        'stages': {f"{each['process']}|{each['key']}": each['lastSecond'] for each in message['stages']},
    }


#: After that a process is killed.
PATIENCE_SECONDS = 15


def end(processes):
    """Asks each to stop, and makes those that do not."""
    for process in processes:
        if process.poll() is None:
            process.terminate()
    give_up = time.time() + PATIENCE_SECONDS
    for process in processes:
        try:
            process.wait(max(0.1, give_up - time.time()))
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()

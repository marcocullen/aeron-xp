"""What the machine is and how busy it is. Read from /proc on Linux, and as far as `ps` and `sysctl` know on a Mac.

Nothing here names a person, a path or a command line: other programs are only counted by kind.
"""
import glob
import os
import platform
import re
import subprocess
import threading
import time

LINUX = os.path.isdir('/proc/self/task')
SHARED = '/dev/shm' if os.path.isdir('/dev/shm') else os.environ.get('TMPDIR', '/tmp')
TICKS = os.sysconf('SC_CLK_TCK')
PROCESSORS = os.cpu_count()

KINDS = [
    ('java', r'^java|gradle'),
    ('browser', r'chrome|chromium|firefox|safari|web content|isolated web|webkit|brave|edge'),
    ('editor', r'idea|code|pycharm|vim|emacs|zed|cursor'),
    ('containers', r'docker|containerd|podman|qemu|virtual'),
    ('script', r'^(node|python|ruby|perl|claude|deno|bun)'),
    ('desktop', r'kwin|plasma|gnome|xorg|xwayland|windowserver|finder|pipewire|pulse|krunner'),
    ('kernel', r'^(kworker|ksoftirqd|rcu|migration|irq/|kswapd|kcompactd|kernel_task)'),
]


def kind(name):
    for label, pattern in KINDS:
        if re.search(pattern, name, re.IGNORECASE):
            return label
    return 'other'


def read(path):
    try:
        with open(path) as file:
            return file.read()
    except OSError:
        return ''


def output(*command):
    try:
        return subprocess.run(command, capture_output=True, text=True, timeout=20).stdout
    except (OSError, subprocess.SubprocessError):
        return ''


def describe():
    """The machine, for the head of every result."""
    if LINUX:
        info = read('/proc/cpuinfo')
        model = re.search(r'model name\s*:\s*(.+)', info)
        cores = len(set(re.findall(r'physical id\s*:\s*(\d+)[^\0]*?core id\s*:\s*(\d+)', info))) or None
        memory = int(re.search(r'MemTotal:\s*(\d+)', read('/proc/meminfo'))[1]) * 1024
    else:
        model = re.search(r'(.+)', output('sysctl', '-n', 'machdep.cpu.brand_string'))
        cores = int(output('sysctl', '-n', 'hw.physicalcpu') or 0) or None
        memory = int(output('sysctl', '-n', 'hw.memsize') or 0)
    java = subprocess.run(['java', '-version'], capture_output=True, text=True).stderr.splitlines()
    return {
        'processor': model[1].strip() if model else platform.processor(),
        'cores': cores,
        'processors': PROCESSORS,
        'memoryGB': round(memory / 2**30, 1),
        'system': f'{platform.system()} {platform.release()}',
        'java': java[1].split('(')[0].strip() + ', ' + java[0].split('"')[1] if len(java) > 1 else 'unknown',
        'governor': read('/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor').strip() or None,
        'largestUdpReceiveBuffer': int(read('/proc/sys/net/core/rmem_max') or 0) or None,
    }


def cpu_seconds():
    """Processor time so far of every process, by id: (name, seconds)."""
    times = {}
    if LINUX:
        for path in glob.glob('/proc/[0-9]*/stat'):
            stat = read(path)
            if stat:
                name, rest = stat[stat.index('(') + 1:].rsplit(')', 1)
                fields = rest.split()
                times[int(path.split('/')[2])] = (name, (int(fields[11]) + int(fields[12])) / TICKS)
        return times
    for line in output('ps', '-Ao', 'pid=,time=,comm=').splitlines():
        pid, spent, name = line.split(None, 2)
        seconds = 0.0
        for part in re.split(r'[-:]', spent):
            seconds = seconds * 60 + float(part)
        times[int(pid)] = (os.path.basename(name), seconds)
    return times


def thread_seconds(pid):
    """Processor time of each thread of a process, by name. Threads of one name are added up. Empty on a Mac."""
    threads = {}
    for path in glob.glob(f'/proc/{pid}/task/[0-9]*/stat'):
        stat = read(path)
        if stat:
            name, rest = stat[stat.index('(') + 1:].rsplit(')', 1)
            fields = rest.split()
            threads[name] = threads.get(name, 0) + (int(fields[11]) + int(fields[12])) / TICKS
    return threads


def waiting_seconds():
    """Time in which something had to wait for a processor. None where the system does not say."""
    some = re.search(r'some .*total=(\d+)', read('/proc/pressure/cpu'))
    return int(some[1]) / 1e6 if some else None


def udp_drops():
    """Datagrams lost because a buffer was full, on the whole machine since it started. None if unknown."""
    if LINUX:
        names, values = [line.split()[1:] for line in read('/proc/net/snmp').splitlines() if line.startswith('Udp:')]
        udp = dict(zip(names, map(int, values)))
        return udp['RcvbufErrors'] + udp['SndbufErrors']
    full = re.search(r'(\d+) dropped due to full socket buffers', output('netstat', '-s', '-p', 'udp'))
    return int(full[1]) if full else None


def drops_by_socket():
    """The same for each socket that is open now, by its number."""
    drops = {}
    for path in ('/proc/net/udp', '/proc/net/udp6'):
        for line in read(path).splitlines()[1:]:
            fields = line.split()
            drops[fields[9]] = int(fields[12])
    return drops


def sockets_of(pid):
    numbers = set()
    for path in glob.glob(f'/proc/{pid}/fd/*'):
        try:
            found = re.match(r'socket:\[(\d+)]', os.readlink(path))
        except OSError:
            continue
        if found:
            numbers.add(found[1])
    return numbers


def own_memory(pid):
    """Memory of a process that is not shared with others, in bytes."""
    if LINUX:
        found = re.search(r'RssAnon:\s*(\d+)', read(f'/proc/{pid}/status'))
        return int(found[1]) * 1024 if found else 0
    return int(output('ps', '-o', 'rss=', '-p', str(pid)).strip() or 0) * 1024


def shared_memory(prefix):
    """What the Media Drivers' directories with this prefix take, in bytes: what is in use, not what is mapped."""
    total = 0
    for root in glob.glob(os.path.join(SHARED, prefix + '*')):
        for directory, _, files in os.walk(root):
            for name in files:
                try:
                    total += os.stat(os.path.join(directory, name)).st_blocks * 512
                except OSError:
                    pass
    return total


def quiet_check(own_pids, seconds=2):
    """How busy the machine is with other things, just before a run."""
    own = set(own_pids) | {os.getpid()}
    before = cpu_seconds()
    time.sleep(seconds)
    kinds = {}
    for pid, (name, spent) in cpu_seconds().items():
        if pid not in own:
            share = (spent - time_before(before, pid, spent)) / seconds
            kinds[kind(name)] = kinds.get(kind(name), 0) + share
    top = sorted(kinds.items(), key=lambda each: -each[1])
    return {
        'loadAverage': [round(each, 2) for each in os.getloadavg()],
        'otherProgramsProcessors': round(sum(kinds.values()), 2),
        'otherProgramsByKind': {name: round(share, 2) for name, share in top if share >= 0.01},
    }


def time_before(known, pid, now):
    """What a process had used at the last look. Nothing if it has started since, also under the number of one that has gone.
    One that came and went between two looks is never seen, so a run also says how often something waited for a processor."""
    before = known[pid][1] if pid in known else 0
    return before if before <= now else 0


class Sampler(threading.Thread):
    """Looks at the machine and at our processes once a second."""

    def __init__(self, pipeline):
        super().__init__(name='sampler', daemon=True)
        self.pipeline = pipeline
        self.samples = []
        self.peak_memory = {'totalMB': 0}
        self.known = {}
        #: Processor time that others used since the start, by kind.
        self.others = {}
        self.stopped = threading.Event()

    def run(self):
        while not self.stopped.is_set():
            try:
                self.look()
            except (OSError, ValueError, IndexError, KeyError):
                pass  # A process that ended while we looked. The next look is a second away.
            self.stopped.wait(1)

    def look(self):
        own = self.pipeline.pids()
        ours = {os.getpid(), *own.values()}
        drops = drops_by_socket() if LINUX else {}
        times = cpu_seconds()
        # Added up from every program. The system's own total is too low: Linux takes a look now and then, and a thread that
        # sleeps and wakes thousands of times a second is mostly missed.
        for pid, (name, spent) in times.items():
            if pid not in ours and self.known:
                used = spent - time_before(self.known, pid, spent)
                self.others[kind(name)] = self.others.get(kind(name), 0) + used
        self.known = times
        self.samples.append({
            'time': time.time(),
            'others': dict(self.others),
            'waiting': waiting_seconds(),
            'udpDrops': udp_drops(),
            'processes': {name: {
                'pid': pid, 'cpu': times[pid][1], 'threads': thread_seconds(pid),
                'udpDrops': sum(drops.get(number, 0) for number in sockets_of(pid)) if LINUX else None,
            } for name, pid in own.items() if pid in times},
            'self': times.get(os.getpid(), ('', 0))[1],
        })
        if len(self.samples) % 3 == 1:
            memory = {name: own_memory(pid) for name, pid in own.items()}
            shared = shared_memory(self.pipeline.prefix)
            total = sum(memory.values()) + shared
            if total / 2**20 > self.peak_memory['totalMB']:
                self.peak_memory = {
                    'totalMB': round(total / 2**20), 'sharedMB': round(shared / 2**20),
                    'processesMB': {name: round(each / 2**20) for name, each in memory.items()},
                }

    def window(self, start, end):
        """What was used between two times, or None if it was too short to say."""
        inside = [each for each in self.samples if start <= each['time'] <= end]
        if len(inside) < 2:
            return None
        first, last = inside[0], inside[-1]
        took = last['time'] - first['time']
        processes = {}
        for name, after in last['processes'].items():
            before = first['processes'].get(name)
            if before is None or before['pid'] != after['pid']:
                continue
            threads = {each: (spent - before['threads'].get(each, 0)) / took for each, spent in after['threads'].items()}
            busiest = sorted(threads.items(), key=lambda each: -each[1])[:3]
            processes[name] = {
                'processors': round((after['cpu'] - before['cpu']) / took, 3),
                'busiestThreads': {each: round(share, 3) for each, share in busiest if share >= 0.01},
                'udpDrops': None if after['udpDrops'] is None else max(0, after['udpDrops'] - before['udpDrops']),
            }
        ours = sum(each['processors'] for each in processes.values()) + (last['self'] - first['self']) / took
        others = {name: (spent - first['others'].get(name, 0)) / took for name, spent in last['others'].items()}
        kinds = sorted(others.items(), key=lambda each: -each[1])
        return {
            'seconds': round(took, 1),
            'machineBusy': round((ours + sum(others.values())) / PROCESSORS, 3),
            'otherProgramsProcessors': round(sum(others.values()), 2),
            'otherProgramsByKind': {name: round(each, 2) for name, each in kinds if each >= 0.01},
            'somethingWaitedForAProcessor': None if last['waiting'] is None
            else round((last['waiting'] - first['waiting']) / took, 3),
            'udpDrops': None if last['udpDrops'] is None else last['udpDrops'] - first['udpDrops'],
            'processes': processes,
        }

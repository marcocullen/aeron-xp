"""Ctrl-C and its like, at moments when nothing gets lost by it."""
import contextlib
import signal
import threading

SIGNALS = (signal.SIGINT, signal.SIGTERM, signal.SIGHUP)


class Interrupts:
    """The first one ends what the main thread does, with a KeyboardInterrupt. What follows is the stopping, and nothing may
    cut that short."""

    def __init__(self):
        self.depth = 0
        self.pending = False

    def listen(self):
        for number in SIGNALS:
            signal.signal(number, self.arrived)

    def ignore(self):
        for number in SIGNALS:
            signal.signal(number, signal.SIG_IGN)

    def arrived(self, *_):
        if self.depth > 0:
            self.pending = True
            return
        self.ignore()
        raise KeyboardInterrupt

    @contextlib.contextmanager
    def postponed(self):
        """For a few lines that must not be left half done, such as starting a process and noting that it runs."""
        # Signals only ever reach the main thread. Blocking them instead would also block them in a process started here.
        if threading.current_thread() is not threading.main_thread():
            yield
            return
        self.depth += 1
        try:
            yield
        finally:
            self.depth -= 1
            if self.pending and self.depth == 0:
                self.pending = False
                self.arrived()

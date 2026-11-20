import importlib.util
from pathlib import Path
import unittest
spec = importlib.util.spec_from_file_location('l2', Path(__file__).with_name('l2-window.py'))
l2 = importlib.util.module_from_spec(spec); spec.loader.exec_module(l2)


def at(seconds):
    return l2.instant('2026-09-20T00:00:00Z') + l2.dt.timedelta(seconds=seconds)


class WindowTest(unittest.TestCase):
    def test_single_open_is_100_only_with_explicit_duration(self):
        self.assertEqual(100, l2.measure([(at(0), 'OPEN', None)], at(10), at(100))['open_percent'])

    def test_closed_tail_counts_to_measurement_end(self):
        events = [(at(0), 'OPEN', None), (at(20), 'CLOSED', 'timeout')]
        self.assertEqual(20, l2.measure(events, at(0), at(100))['open_percent'])

    def test_reopened_tail_counts_to_measurement_end(self):
        events = [(at(0), 'OPEN', None), (at(20), 'CLOSED', 'timeout'), (at(40), 'OPEN', None)]
        self.assertEqual(80, l2.measure(events, at(0), at(100))['open_percent'])

    def test_warmup_and_teardown_are_excluded(self):
        events = [(at(0), 'CLOSED', 'boot'), (at(10), 'OPEN', None), (at(110), 'CLOSED', 'stop')]
        self.assertEqual(100, l2.measure(events, at(20), at(100))['open_percent'])

    def test_unknown_initial_state_fails(self):
        with self.assertRaises(ValueError):
            l2.measure([(at(20), 'OPEN', None)], at(0), at(100))

    def test_empty_window_fails(self):
        with self.assertRaises(ValueError):
            l2.measure([(at(0), 'OPEN', None)], at(0), at(0))

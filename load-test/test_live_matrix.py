import importlib.util
from pathlib import Path
import tempfile
import unittest
from types import SimpleNamespace
spec=importlib.util.spec_from_file_location('live',Path(__file__).with_name('live-matrix.py'))
live=importlib.util.module_from_spec(spec); spec.loader.exec_module(live)


class LiveGuardTest(unittest.TestCase):
    def test_unreadable_spend_never_defaults_to_zero(self):
        with self.assertRaises(OSError): live.read_spend('/nonexistent/pointsman-spend')

    def test_invalid_or_stale_spend_is_refused(self):
        with tempfile.TemporaryDirectory() as root:
            p=Path(root,'spend')
            for value in ('', 'NaN', 'inf', '-1', 'invalid'):
                p.write_text(value)
                with self.assertRaises(ValueError): live.read_spend(str(p))
            p.write_text('0.01')
            self.assertEqual(.01, live.read_spend(str(p)))
            live.os.utime(p,(1,1))
            with self.assertRaises(ValueError): live.read_spend(str(p))

    def test_ceiling_stop_is_an_incomplete_matrix_not_a_pass(self):
        with tempfile.TemporaryDirectory() as root:
            p=Path(root,'spend'); p.write_text('5')
            run=live.Run(root,5)
            args=SimpleNamespace(spend=str(p),meter_max_age_seconds=15)
            live.live_cases(None,run,'test','model',{},args)
            self.assertEqual(1,len(run.failures()))

    def test_prose_only_does_not_qualify_tools(self):
        self.assertFalse(live.valid_tool_calls(None))
        self.assertFalse(live.valid_tool_calls([]))
        self.assertFalse(live.valid_tool_calls([{'id':'id','type':'function','function':{'name':'get_weather','arguments':'bad'}}]))
        self.assertTrue(live.valid_tool_calls([{'id':'id','type':'function','function':{'name':'get_weather','arguments':'{"city":"Helsinki"}'}}]))

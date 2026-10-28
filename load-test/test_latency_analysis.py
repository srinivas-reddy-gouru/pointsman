import unittest, math
import importlib.util, pathlib
spec=importlib.util.spec_from_file_location('latency_analysis',pathlib.Path(__file__).with_name('analyze-latency.py'))
module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
parse,analyze,quantile=module.parse,module.analyze,module.quantile
class AnalysisTests(unittest.TestCase):
 def test_label_order_and_boundary_delta(self):
  a=parse('gateway_stage_seconds_count{stage="identity.auth",instance="one"} 20\ngateway_stage_seconds_sum{instance="one",stage="identity.auth"} .1\ngateway_stage_seconds_bucket{le="0.001",stage="identity.auth",instance="one"} 20\ngateway_stage_seconds_bucket{le="+Inf",stage="identity.auth",instance="one"} 20')
  b=parse('gateway_stage_seconds_count{instance="one",stage="identity.auth"} 30\ngateway_stage_seconds_sum{stage="identity.auth",instance="one"} .105\ngateway_stage_seconds_bucket{stage="identity.auth",le="0.001",instance="one"} 30\ngateway_stage_seconds_bucket{stage="identity.auth",le="+Inf",instance="one"} 30')
  t=analyze(a,b)['timers'][0];self.assertEqual(t['count'],10);self.assertAlmostEqual(t['mean_ms'],.5);self.assertEqual(t['p99']['upper_ms'],1)
 def test_journal_components_use_deltas_and_have_no_invented_percentiles(self):
  a=parse('gateway_usage_journal_io_duration_seconds_count{op="record"} 10\ngateway_usage_journal_io_duration_seconds_sum{op="record"} .03')
  b=parse('gateway_usage_journal_io_duration_seconds_count{op="record"} 14\ngateway_usage_journal_io_duration_seconds_sum{op="record"} .04')
  t=analyze(a,b)['timers'][0];self.assertEqual(t['count'],4);self.assertAlmostEqual(t['mean_ms'],2.5);self.assertIsNone(t['p99'])
 def test_reset_rejected(self):
  a=parse('gateway_stage_seconds_count{stage="x"} 20');b=parse('gateway_stage_seconds_count{stage="x"} 10')
  with self.assertRaises(ValueError):analyze(a,b)
 def test_unbounded_not_invented(self):
  self.assertEqual(quantile({.01:1,math.inf:100},.99),{'unbounded':True})
 def test_no_calls_is_missing_not_zero(self):
  a=parse('gateway_stage_seconds_count{stage="x"} 20\ngateway_stage_seconds_sum{stage="x"} 2')
  self.assertEqual(analyze(a,a)['timers'],[])
 def test_percentile_interpolation(self):
  q=quantile({.001:10,.005:20,math.inf:20},.75);self.assertAlmostEqual(q['estimate_ms'],3)
if __name__=='__main__':unittest.main()

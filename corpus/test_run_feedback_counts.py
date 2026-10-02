"""AQ07: the corpus runner counts what the gateway SAID about each rating, and never calls a 202 'applied'."""
import importlib.util
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location("corpus_run", Path(__file__).with_name("run.py"))
run = importlib.util.module_from_spec(spec)
spec.loader.exec_module(run)


class FeedbackOutcomeTest(unittest.TestCase):
    def test_each_status_lands_in_its_own_bucket(self):
        self.assertEqual(run.feedback_outcome(202), "_fb_acknowledged")
        self.assertEqual(run.feedback_outcome(429), "_fb_rate_limited")
        self.assertEqual(run.feedback_outcome(0), "_fb_transport_error")
        for status in (400, 401, 403, 404, 503):
            self.assertEqual(run.feedback_outcome(status), "_fb_refused")

    def test_no_bucket_is_called_applied(self):
        source = Path(__file__).with_name("run.py").read_text()
        self.assertNotIn('"_fb_applied"', source)
        self.assertIn("APPLIED IS UNKNOWN", source)


if __name__ == "__main__":
    unittest.main()

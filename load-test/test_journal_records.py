import importlib.util
from pathlib import Path
import subprocess
import tempfile
import unittest

HELPER = Path(__file__).with_name('journal-records.py')
spec = importlib.util.spec_from_file_location('journal_records', HELPER)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)

class JournalInventoryTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        (self.root / 'journal.lock').touch()
    def run_helper(self, *args):
        return subprocess.run(['python3', str(HELPER), str(self.root), *args], capture_output=True, text=True, timeout=5)
    def test_nested_records_not_hidden(self):
        slot = self.root / 's00'; slot.mkdir()
        (slot / 'a.json').write_text('{}'); (slot / 'a.d.dispatch.intent').write_text('{}')
        self.assertEqual(self.run_helper('count').stdout.strip(), '2')
        self.assertEqual(self.run_helper('count', '--selector', 'request').stdout.strip(), '1')
        self.assertEqual(self.run_helper('drain').returncode, 2)
    def test_carried_reservation_is_pending_and_blocks_downgrade(self):
        (self.root / 'a.reservation').write_text('{}')
        self.assertEqual(self.run_helper('count').stdout.strip(), '1')
        self.assertEqual(self.run_helper('drain').returncode, 2)
    def test_quarantine_refuses_drain(self):
        q = self.root / 'q'; q.mkdir(); (q / 'a.unreadable').write_text('broken')
        self.assertEqual(self.run_helper('drain').returncode, 2)
    def test_empty_known_slots_allow_drain(self):
        (self.root / 's00').mkdir(); (self.root / 'q').mkdir()
        self.assertEqual(self.run_helper('drain').returncode, 0)
    def test_archived_held_evidence_is_listed_never_pending_and_refuses_drain(self):
        # Step 3, B4: a/ holds held settlement records an operator archived after attesting them
        a = self.root / 'a'; a.mkdir(); (a / ('e.%s.held.json' % ('0' * 64))).write_text('{}')
        self.assertEqual(self.run_helper('count').stdout.strip(), '0')
        self.assertEqual(self.run_helper('count', '--selector', 'archived').stdout.strip(), '1')
        self.assertEqual(self.run_helper('drain').returncode, 2)
    def test_unknown_directory_refuses(self):
        (self.root / 'forgotten').mkdir()
        self.assertEqual(self.run_helper('drain').returncode, 2)
        self.assertEqual(self.run_helper('count').returncode, 2)
    def test_symlink_refuses(self):
        (self.root / 's00').symlink_to(self.root, target_is_directory=True)
        self.assertEqual(self.run_helper('count').returncode, 2)
    def test_temporary_file_is_not_drained(self):
        (self.root / 'a.tmp').touch()
        self.assertEqual(self.run_helper('drain').returncode, 2)
    def test_missing_lock_refuses_without_creating_one(self):
        (self.root / 'journal.lock').unlink()
        self.assertEqual(self.run_helper('drain').returncode, 2)
        self.assertFalse((self.root / 'journal.lock').exists())
    def test_manifest_preserves_relative_layout(self):
        (self.root / 's00').mkdir(); (self.root / 's00/a.json').write_text('{}')
        result = self.run_helper('manifest')
        self.assertEqual(result.returncode, 0)
        self.assertIn('  s00/a.json', result.stdout)
    def test_posix_owner_prevents_drain(self):
        with module.exclusive(self.root):
            self.assertEqual(self.run_helper('drain').returncode, 2)
    def test_missing_directory_is_not_zero(self):
        p = self.root / 'missing'
        result = subprocess.run(['python3', str(HELPER), str(p), 'count'], capture_output=True, text=True, timeout=5)
        self.assertEqual(result.returncode, 2); self.assertEqual(result.stdout, '')

if __name__ == '__main__':
    unittest.main()

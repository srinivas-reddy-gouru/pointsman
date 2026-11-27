"""A forced add must not bypass the pre-publication secret-path guard."""
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

GUARD = Path(__file__).resolve().parents[1] / 'check_secret_files.py'

class SecretPathGuardTest(unittest.TestCase):
    def test_tracked_runtime_env_refused_template_allowed(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            subprocess.run(['git', 'init', '-q', d], check=True)
            (root / 'docker').mkdir()
            (root / 'docker/.env.example').write_text('TOKEN=replace-me\n')
            subprocess.run(['git', '-C', d, 'add', 'docker/.env.example'], check=True)
            good = subprocess.run([sys.executable, str(GUARD)], cwd=d, capture_output=True)
            self.assertEqual(good.returncode, 0)
            (root / '.env.production').write_text('TOKEN=fixture-only\n')
            subprocess.run(['git', '-C', d, 'add', '-f', '.env.production'], check=True)
            bad = subprocess.run([sys.executable, str(GUARD)], cwd=d, capture_output=True)
            self.assertNotEqual(bad.returncode, 0)
            self.assertIn(b'.env.production', bad.stdout)
            self.assertNotIn(b'fixture-only', bad.stdout)
            nested = subprocess.run([sys.executable, str(GUARD)], cwd=root / 'docker', capture_output=True)
            self.assertNotEqual(nested.returncode, 0)
            self.assertIn(b'.env.production', nested.stdout)

if __name__ == '__main__': unittest.main()

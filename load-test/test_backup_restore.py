"""Restore preflight and terminal lifecycle regressions; fake commands, no containers."""
import os
import pathlib
import subprocess
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).with_name("run-backup-restore.sh")


class RestoreLifecycleTest(unittest.TestCase):
    def test_preflight_preserves_existing_resources_and_evidence(self):
        repo = SCRIPT.parent.parent
        for case in ('occupied-container','occupied-volume','engine-failure','existing-evidence','invalid-count'):
         with tempfile.TemporaryDirectory(prefix='restore-preflight-') as td:
          root=pathlib.Path(td);bin=root/'bin';bin.mkdir();calls=root/'calls';e=root/'evidence'
          if case=='existing-evidence':e.mkdir();(e/'retained.txt').write_text('must survive')
          for tool in ('curl','jq','sha256sum','awk','comm'):
           p=bin/tool;p.write_text('#!/bin/sh\nexit 0\n');p.chmod(0o755)
          p=bin/'docker';p.write_text('''#!/bin/sh
        printf '%s\\n' "$*" >> "$CALLS"
        case "$CASE:$*" in
         engine-failure:ps*) exit 9;;
         occupied-container:ps*) echo old-container;;
         occupied-volume:volume*) echo old-volume;;
        esac
        ''');p.chmod(0o755)
          env=os.environ|{'PATH':str(bin)+':/usr/bin:/bin','CASE':case,'CALLS':str(calls),'RESTORE_EVIDENCE_DIR':str(e),'RESTORE_SEED_ROWS':'-1' if case=='invalid-count' else '0'}
          r=subprocess.run(['bash',str(repo/'load-test/run-backup-restore.sh')],env=env,capture_output=True,text=True,timeout=5)
          assert r.returncode==2,(case,r.returncode,r.stderr)
          log=calls.read_text() if calls.exists() else ''
          assert all(line.startswith(('ps -aq ', 'volume ls -q ')) for line in log.splitlines()),log
          if case=='existing-evidence':assert (e/'retained.txt').read_text()=='must survive'
          pass

    def test_terminal_verdict_follows_verified_cleanup(self):
        text = SCRIPT.read_text()
        fn = text[text.index("cleanup() {"):text.index("\nnow()")]
        for mode,expected in [('success',0),('down-fails',15),('resources-remain',15),('setup-failed',9)]:
         with tempfile.TemporaryDirectory(prefix='restore-cleanup-') as td:
          root=pathlib.Path(td);bin=root/'bin';bin.mkdir();(root/'status').write_text('RUNNING\n')
          docker=bin/'docker';docker.write_text('#!/bin/sh\nif [ "$MODE" = resources-remain ]; then echo owned-leftover; fi\n');docker.chmod(0o755)
          script='''set -Eeuo pipefail
        PROJECT=fixture
        EVIDENCE_DIR="$EVIDENCE"
        KEEP_STACK=0
        completed=1
        compose() {
         test "$(cat "$EVIDENCE_DIR/status")" = RUNNING || return 19
         if [ "$1" = down ] && [ "$MODE" = down-fails ]; then return 1; fi
        }
        '''+fn+'''\ntrap cleanup EXIT
        if [ "$MODE" = setup-failed ]; then completed=0; exit 9; fi
        exit 0
        '''
          result=subprocess.run(['bash','-c',script],env=os.environ|{'PATH':str(bin)+':'+os.environ['PATH'],'MODE':mode,'EVIDENCE':str(root)},capture_output=True,text=True,timeout=5)
          assert result.returncode==expected,(mode,result.returncode,result.stderr)
          assert (root/'status').read_text().strip()==('PASS' if expected==0 else 'FAIL')
          assert (root/'terminal.json').exists()
          pass


if __name__ == "__main__":
    unittest.main()

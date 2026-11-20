"""Restore preflight and terminal lifecycle regressions; fake commands, no containers."""
import json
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

    def test_acceptance_mode_is_refused_without_the_v1_profile_before_touching_docker(self):
        # Step 3, B5: the acceptance matrix accepts the manifest/journal/applier recovery, which only the v1 profile runs
        repo = SCRIPT.parent.parent
        for value, v1 in (('true', 'false'), ('yes', 'true')):
            with tempfile.TemporaryDirectory(prefix='restore-acceptance-') as td:
                root = pathlib.Path(td); bin = root / 'bin'; bin.mkdir(); calls = root / 'calls'
                for tool in ('curl', 'jq', 'sha256sum', 'awk', 'comm', 'python3'):
                    p = bin / tool; p.write_text('#!/bin/sh\nexit 0\n'); p.chmod(0o755)
                p = bin / 'docker'; p.write_text('#!/bin/sh\nprintf "%s\\n" "$*" >> "$CALLS"\n'); p.chmod(0o755)
                env = os.environ | {'PATH': str(bin) + ':/usr/bin:/bin', 'CALLS': str(calls), 'RESTORE_ACCEPTANCE': value,
                                    'RESTORE_V1': v1, 'RESTORE_EVIDENCE_DIR': str(root / 'evidence')}
                r = subprocess.run(['bash', str(repo / 'load-test/run-backup-restore.sh')], env=env, capture_output=True,
                                   text=True, timeout=5)
                self.assertEqual(r.returncode, 2, r.stderr)
                self.assertFalse(calls.exists(), 'refused before any docker call')

    def test_every_acceptance_hook_is_defined_in_the_sourced_file(self):
        import re
        main = SCRIPT.read_text()
        acc = SCRIPT.with_name('recovery-acceptance.sh').read_text()
        called = set(re.findall(r'\b(acc_[a-z_]+)\b', main))
        defined = set(re.findall(r'^(acc_[a-z_]+)\(\)', acc, re.M))
        self.assertTrue(called, 'the main drill calls acceptance hooks')
        self.assertEqual(called - defined, set())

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


    def test_a_failed_run_keeps_its_owned_fixture_as_evidence(self):
        # Review 36: the 7 October restore failure lost its source state to cleanup. A run that did not pass now stops its
        # writers and keeps containers and volumes; RESTORE_RETAIN_ON_FAILURE=0 restores the old removal.
        text = SCRIPT.read_text()
        fn = text[text.index("cleanup() {"):text.index("\nnow()")]
        for retain, failures, expect_down in [('1', '3', False), ('0', '3', True), ('1', '0', True)]:
         with tempfile.TemporaryDirectory(prefix='restore-retain-') as td:
          root=pathlib.Path(td);bin=root/'bin';bin.mkdir();(root/'status').write_text('RUNNING\n');calls=root/'calls'
          docker=bin/'docker';docker.write_text('#!/bin/sh\nprintf "docker %s\\n" "$*" >> "$CALLS"\ncase "$*" in "volume ls"*) [ "$RETAIN" = 1 ] && [ "$FAILS" != 0 ] && echo fixture_pg_source;; esac\nexit 0\n');docker.chmod(0o755)
          script='''set -Eeuo pipefail
        PROJECT=fixture
        EVIDENCE_DIR="$EVIDENCE"
        KEEP_STACK=0
        completed=1
        failures=$FAILS
        RESTORE_RETAIN_ON_FAILURE=$RETAIN
        compose() { printf 'compose %s\\n' "$*" >> "$CALLS"; }
        '''+fn+'''\ntrap cleanup EXIT
        if [ "$FAILS" != 0 ]; then exit 1; fi
        exit 0
        '''
          r=subprocess.run(['bash','-c',script],env=os.environ|{'PATH':str(bin)+':'+os.environ['PATH'],'EVIDENCE':str(root),'CALLS':str(calls),'RETAIN':retain,'FAILS':failures},capture_output=True,text=True,timeout=5)
          log=calls.read_text()
          term=json.loads((root/'terminal.json').read_text())
          if expect_down:
           assert 'compose down --volumes' in log,(retain,failures,log)
          else:
           assert 'compose down' not in log and 'volume rm' not in log and 'compose stop' in log,(log)
           assert (root/'retained-volumes.txt').read_text().strip()=='fixture_pg_source'
           assert term['stack_retained']=='retained-on-failure'
          assert (root/'status').read_text().strip()==('PASS' if failures=='0' else 'FAIL'),(retain,failures)

    def test_a_failed_diagnostic_read_is_recorded_and_never_stops_the_drill(self):
        # Review 38: a capture must distinguish a failed read from a store that is down, and must not change the drill.
        text = SCRIPT.read_text()
        fn = text[text.index("DIAG_SEQ=0"):text.index("# restore_into <volume>")]
        with tempfile.TemporaryDirectory(prefix='restore-diag-') as td:
          root=pathlib.Path(td);(root/'journal').mkdir();(root/'journal'/'x.json').write_text('{}')
          script='''set -Eeuo pipefail
        EVIDENCE_DIR="$ROOT"; JOURNAL_DIR="$ROOT/journal"; COUNTER_SERVICE=redis-counter; RESTORE_DIAG=true
        now() { echo 1; }
        journal_manifest() { echo manifest; }
        compose() {
          case "$1 $2" in
            "ps --status") printf 'redis-counter\\npostgres\\n';;
            "ps -a") echo "redis-counter running";;
            "exec -T") return 3;;
          esac
        }
        psql_q() { return 4; }
        '''+fn+'''
        diag failing-reads
        echo survived
        '''
          r=subprocess.run(['bash','-c',script],env=os.environ|{'ROOT':str(root)},capture_output=True,text=True,timeout=10)
          assert r.returncode==0 and 'survived' in r.stdout,(r.returncode,r.stderr)
          meta=(root/'diag'/'01-failing-reads'/'meta.tsv').read_text()
          assert 'counter_store\tcaptured\t1\t3' in meta,meta
          assert 'table\tusage_charges\tread_failed' in meta and 'absent' not in meta,meta
          assert 'journal\tcaptured' in meta,meta

    def test_d2_one_state_policy_for_what_the_held_request_left_on_a_counter(self):
        # D-2 (8 Oct 2026) and review 42: DEFERRED gives the reservation only when the source reservation agrees;
        # APPLIED gives the actual cost; every other state, a duplicate or a contradiction establishes nothing.
        text = SCRIPT.read_text()
        start = text.index("held_counter_micros() {")
        fn = text[start:text.index("\n}\n", start) + 3]
        cases = [  # (journal entries, source rows, key, expected)
            ([('K', 'r1', 34, 'DEFERRED')], ['r1|K|34|ADMITTED|'], 'K', '34'),
            ([('K', 'r1', 34, 'DEFERRED')], ['r1|K|36|ADMITTED|'], 'K', 'contradicted'),
            ([('K', 'r1', 34, 'DEFERRED')], ['r1|K|34|SETTLED|35'], 'K', 'contradicted'),
            ([('K', 'r1', 34, 'DEFERRED')], ['r1|OTHER|34|ADMITTED|'], 'K', 'contradicted'),
            ([('K', 'r1', 34, 'DEFERRED')], [], 'K', 'no-source-row'),
            ([('K', 'r1', 36, 'APPLIED')], [], 'K', '35'),
            ([('K', 'r1', 34, 'UNKNOWN')], [], 'K', 'unsupported:UNKNOWN'),
            ([('K', 'r1', 34, 'FENCED')], [], 'K', 'unsupported:FENCED'),
            ([('K', 'r1', 34, 'NOT_APPLIED')], [], 'K', 'unsupported:NOT_APPLIED'),
            ([('K', 'r1', 34, 'NONE')], [], 'K', 'unsupported:NONE'),
            ([('K', 'r1', 34, None)], [], 'K', 'unsupported:absent'),
            ([('K', 'r1', 34, 'DEFERRED'), ('K', 'r2', 34, 'DEFERRED')], [], 'K', 'entries:2'),
            ([('K', 'r1', 34, 'DEFERRED')], [], 'ABSENT', 'entries:0'),
        ]
        for entries, rows, key, want in cases:
          with tempfile.TemporaryDirectory(prefix='restore-held-') as td:
            root=pathlib.Path(td)
            counters=[dict({'counterKey': k, 'counterReservationId': rid, 'reservedMicros': rv},
                           **({'legacyAdjustment': st} if st is not None else {})) for k, rid, rv, st in entries]
            (root/'held-journal-entry.json').write_text(json.dumps({'costUsd': 3.5e-05, 'settlement': {'counters': counters}}))
            (root/'failure-held-reservations.psv').write_text(''.join(r + '\n' for r in rows))
            r=subprocess.run(['bash','-c','set -euo pipefail\nEVIDENCE_DIR="$1"; HELD_COST_MICROS=35\n'+fn+'\nheld_counter_micros "$2"','x',str(root),key],
                             capture_output=True,text=True,timeout=10)
            assert r.stdout.strip()==want,(entries,rows,key,r.stdout,r.stderr)

    def test_a_large_log_never_reads_as_absent_under_pipefail(self):
        # The quarantine-log check said "no" although the line was in the log: `producer | grep -q` exits early, the
        # producer dies of SIGPIPE and pipefail reports failure. The repaired check greps a captured file.
        script = '''set -o pipefail
        produce() { seq 1 200000; echo "needle line"; seq 1 200000; }
        old="$(produce | grep -q "needle line" && echo yes || echo no)"
        produce > "$T/log"; new="$(grep -qF "needle line" "$T/log" && echo yes || echo no)"
        echo "$old $new"'''
        with tempfile.TemporaryDirectory() as td:
          r=subprocess.run(['bash','-c',script],env=os.environ|{'T':td},capture_output=True,text=True,timeout=30)
          old,new=r.stdout.split()
          assert new=='yes',r.stdout
          assert old=='no',('the control must show the original false negative', r.stdout)
        text = SCRIPT.read_text()
        assert 'compose logs --no-color gateway 2>/dev/null | grep -q' not in text

if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env bash
# Source this file; all callers share the same strict legacy/epoch layout contract.
JOURNAL_RECORDS_HELPER="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/journal-records.py"
journal_scan() { python3 "$JOURNAL_RECORDS_HELPER" "$@"; }

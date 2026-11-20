#!/usr/bin/env bash
set -Eeuo pipefail
source "$(dirname "$0")/journal-records.sh"
journal_scan "${1:?Usage: journal-drain-check.sh STOPPED_JOURNAL_DIRECTORY}" drain

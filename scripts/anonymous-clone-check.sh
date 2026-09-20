#!/usr/bin/env bash
# Read-only public reachability check. Never use the operator's credential helpers,
# .netrc, URL rewrites, extra HTTP headers, askpass, or repository-local Git config.
set -euo pipefail
url="${1:?public HTTPS clone URL}"
ref="${2:-HEAD}"
case "$url" in https://*) ;; *) echo 'public clone requires an HTTPS URL' >&2; exit 2 ;; esac
case "${url#https://}" in *@*) echo 'credential-bearing clone URL refused' >&2; exit 2 ;; esac
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
env -i PATH="$PATH" HOME="$scratch" XDG_CONFIG_HOME="$scratch" \
  GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_TERMINAL_PROMPT=0 \
  GIT_ASKPASS=/bin/false git -C "$scratch" -c credential.helper= \
  -c http.extraHeader= -c http.lowSpeedLimit=1 -c http.lowSpeedTime=20 \
  ls-remote --exit-code "$url" "$ref"

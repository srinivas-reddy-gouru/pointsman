#!/usr/bin/env bash
cd "$(dirname "$0")"
[ -f .gateway-pids ] && xargs kill < .gateway-pids 2>/dev/null || true
rm -f .gateway-pids
echo "gateways stopped"

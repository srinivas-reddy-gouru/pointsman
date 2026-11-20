#!/usr/bin/env bash
# Overnight bake-off: five models, 600 requests each, sequentially.
#
# A failure in one model does NOT stop the others - deliberately no `set -e`.
# Each run is independently resumable (run.py skips ids already in its output),
# so a dropped connection costs the reconnect rather than the run.
#
# Usage, from the corpus directory:
#   export POINTSMAN_KEY=pointsman_test_...
#   nohup ./bakeoff.sh > bakeoff.log 2>&1 &
#
# `nohup` and the trailing `&` mean it survives the terminal closing and your
# laptop staying awake is the only requirement. Check on it later with:
#   tail -f bakeoff.log

set -uo pipefail   # NOT -e: one model failing must not abort the rest

if [ -z "${POINTSMAN_KEY:-}" ]; then
  echo "set POINTSMAN_KEY first"
  exit 1
fi

CORPUS=${CORPUS:-chat_corpus_3000.jsonl}
SAMPLE=${SAMPLE:-150}
RPS=${RPS:-2.0}

# Order matters: cheapest first, priciest last. If something goes wrong
# overnight - a rate limit, a dead provider, an exhausted balance - it costs
# the least on the cheap arms, and the expensive arm is the one you can still
# rerun in the morning having lost nothing.
MODELS="gpt-4o-mini:gpt deepseek-chat:ds kimi-k2.6:kimi claude-sonnet-4-5:claude grok-4.3:grok"

echo "bake-off starting $(date)"
echo "sample=$SAMPLE per suite, rps=$RPS, corpus=$CORPUS"
echo

for entry in $MODELS; do
  model="${entry%%:*}"
  out="${entry##*:}.jsonl"

  echo "=========================================================="
  echo "$model -> $out    started $(date +%H:%M:%S)"
  echo "=========================================================="

  python3 run.py --mode bakeoff --model "$model" --sample "$SAMPLE" \
      --rps "$RPS" --out "$out"
  status=$?

  if [ $status -ne 0 ]; then
    echo
    echo "!! $model exited $status - CONTINUING to the next model."
    echo "!! Partial results are in $out and the run is resumable:"
    echo "!!   python3 run.py --mode bakeoff --model $model --sample $SAMPLE --out $out"
  fi

  # Count what actually landed, so the log says something true about each
  # model even if the run died partway.
  if [ -f "$out" ]; then
    lines=$(wc -l < "$out" | tr -d ' ')
    echo "$model finished $(date +%H:%M:%S) with $lines results in $out"
  fi
  echo

  sleep 10   # a breath between models; nothing depends on it
done

echo "=========================================================="
echo "all runs attempted, $(date)"
echo "=========================================================="
echo
echo "scoring each:"
echo

for entry in $MODELS; do
  out="${entry##*:}.jsonl"
  model="${entry%%:*}"
  if [ -f "$out" ]; then
    echo "### $model"
    python3 score.py "$CORPUS" "$out" --no-exec
    echo
  else
    echo "### $model - no output file, run did not start"
    echo
  fi
done

#!/usr/bin/env bash
set -euo pipefail

root_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$root_dir"

out_dir="tmp-compare/dac-suite"
csv_file="${out_dir}/summary.csv"
build_first="false"
max_passes="5"
max_threads="1"
timeout_value="00:02:00"
process_timeout="360s"
optimizer="false"
fanout="true"

usage() {
  cat <<'USAGE'
Usage: scripts/tests/compare-dac-suite.sh [options]

Options:
  --build                  Run ./gradlew buildBothVersions first.
  --out-dir PATH           Directory for SES/DRC/log artifacts. Default: tmp-compare/dac-suite
  --max-passes N           Router max passes. Default: 5
  --max-threads N          Router thread count. Default: 1
  --timeout HH:MM:SS       Router job timeout. Default: 00:02:00
  --process-timeout TIME   External timeout for each Java/Xvfb command. Default: 360s
  --optimizer true|false   Enable route optimizer. Default: false
  --fanout true|false      Enable fanout. Default: true
USAGE
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --build) build_first="true"; shift ;;
    --out-dir) out_dir="${2:?}"; csv_file="${out_dir}/summary.csv"; shift 2 ;;
    --max-passes) max_passes="${2:?}"; shift 2 ;;
    --max-threads) max_threads="${2:?}"; shift 2 ;;
    --timeout) timeout_value="${2:?}"; shift 2 ;;
    --process-timeout) process_timeout="${2:?}"; shift 2 ;;
    --optimizer) optimizer="${2:?}"; shift 2 ;;
    --fanout) fanout="${2:?}"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

if [[ "$build_first" == "true" ]]; then
  ./gradlew buildBothVersions
fi

rm -f "$csv_file"
mkdir -p "$out_dir"

boards=(
  fixtures/Issue508-DAC2020_bm01.dsn
  fixtures/Issue508-DAC2020_bm02.dsn
  fixtures/Issue508-DAC2020_bm04.dsn
  fixtures/Issue508-DAC2020_bm05.dsn
  fixtures/Issue508-DAC2020_bm06.dsn
  fixtures/Issue508-DAC2020_bm07.dsn
  fixtures/Issue508-DAC2020_bm08.dsn
  fixtures/Issue508-DAC2020_bm09.dsn
  fixtures/Issue508-DAC2020_bm10.dsn
  fixtures/Issue508-DAC2020_bm11.dsn
)

for dsn in "${boards[@]}"; do
  case_name="$(basename "${dsn%.*}")"
  echo "=== ${case_name} ==="
  scripts/tests/compare-versions.sh \
    --dsn "$dsn" \
    --out-base "${out_dir}/${case_name}" \
    --max-passes "$max_passes" \
    --max-threads "$max_threads" \
    --timeout "$timeout_value" \
    --process-timeout "$process_timeout" \
    --optimizer "$optimizer" \
    --fanout "$fanout" \
    --no-fail-on-regression \
    --csv "$csv_file"
done

echo
echo "DAC suite summary:"
column -s, -t "$csv_file" || cat "$csv_file"

regressions="$(awk -F, 'NR > 1 && $8 == "regression" { print $1 }' "$csv_file")"
if [[ -n "$regressions" ]]; then
  echo
  echo "Regressions found:"
  echo "$regressions"
  exit 1
fi

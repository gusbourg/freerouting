#!/usr/bin/env bash
set -euo pipefail

root_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$root_dir"

current_jar="build/libs/freerouting-current-executable.jar"
v19_jar="build/libs/freerouting-1.9.0-executable.jar"
dsn=""
out_base="tmp-compare/compare"
max_passes="5"
max_items=""
max_threads="1"
timeout="00:02:00"
process_timeout="360s"
optimizer="false"
fanout="true"
pin_sorting_order=""
current_algorithm=""
build_first="false"
fail_on_regression="true"
csv_file=""
score_epsilon="0.01"

usage() {
  cat <<'USAGE'
Usage: scripts/tests/compare-versions.sh --dsn BOARD.dsn [options]

Options:
  --build                  Run ./gradlew buildBothVersions first.
  --out-base PATH          Output prefix for SES/DRC/log files. Default: tmp-compare/compare
  --max-passes N           Router max passes. Default: 5
  --max-items N            Limit routed items. Default: unset
  --max-threads N          Router thread count. Default: 1
  --timeout HH:MM:SS       Router job timeout. Default: 00:02:00
  --process-timeout TIME   External timeout for each Java/Xvfb command. Default: 360s
  --optimizer true|false   Enable route optimizer. Default: false
  --fanout true|false      Enable fanout. Default: true
  --pin-sorting-order NAME Fanout pin order, for example inner_first or outer_first.
  --current-algorithm NAME Router algorithm to pass only to the current jar.
  --no-fail-on-regression  Print comparison but do not exit non-zero when current is worse.
  --csv PATH               Append a CSV row with DRC metrics and pass/fail status.
  --score-epsilon N        Score tie tolerance after DRC metrics match. Default: 0.01
USAGE
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --build) build_first="true"; shift ;;
    --dsn) dsn="${2:?}"; shift 2 ;;
    --out-base) out_base="${2:?}"; shift 2 ;;
    --max-passes) max_passes="${2:?}"; shift 2 ;;
    --max-items) max_items="${2:?}"; shift 2 ;;
    --max-threads) max_threads="${2:?}"; shift 2 ;;
    --timeout) timeout="${2:?}"; shift 2 ;;
    --process-timeout) process_timeout="${2:?}"; shift 2 ;;
    --optimizer) optimizer="${2:?}"; shift 2 ;;
    --fanout) fanout="${2:?}"; shift 2 ;;
    --pin-sorting-order) pin_sorting_order="${2:?}"; shift 2 ;;
    --current-algorithm) current_algorithm="${2:?}"; shift 2 ;;
    --no-fail-on-regression) fail_on_regression="false"; shift ;;
    --csv) csv_file="${2:?}"; shift 2 ;;
    --score-epsilon) score_epsilon="${2:?}"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

if [[ -z "$dsn" ]]; then
  echo "--dsn is required" >&2
  usage >&2
  exit 2
fi

if [[ "$build_first" == "true" ]]; then
  ./gradlew buildBothVersions
fi

for jar in "$current_jar" "$v19_jar"; do
  if [[ ! -f "$jar" ]]; then
    echo "Missing $jar. Run with --build or run ./gradlew buildBothVersions." >&2
    exit 1
  fi
done

mkdir -p "$(dirname "$out_base")" logs

case_name="$(basename "${dsn%.*}")"
current_ses="${out_base}-current.ses"
v19_ses="${out_base}-v19.ses"
current_log="logs/compare-${case_name}-current.log"
v19_log="logs/compare-${case_name}-v19.log"
current_drc="${out_base}-current.drc.json"
v19_drc="${out_base}-v19.drc.json"
current_drc_log="logs/compare-${case_name}-current-drc.log"
v19_drc_log="logs/compare-${case_name}-v19-drc.log"

router_args=(
  --router.fanout.enabled="$fanout"
  --router.optimizer.enabled="$optimizer"
  --router.max_passes="$max_passes"
  --router.max_threads="$max_threads"
  --router.job_timeout="$timeout"
  --logging.console.level=INFO
  -da
)

if [[ -n "$max_items" ]]; then
  router_args+=(--router.max_items="$max_items")
fi

if [[ -n "$pin_sorting_order" ]]; then
  router_args+=(--router.fanout.pin_sorting_order="$pin_sorting_order")
fi

current_cmd=(
  java -jar "$current_jar"
  -de "$dsn"
  -do "$current_ses"
  --gui.enabled=false
  --api_server.enabled=false
  --mcp_server.enabled=false
  "${router_args[@]}"
)

if [[ -n "$current_algorithm" ]]; then
  current_cmd+=(--router.algorithm="$current_algorithm")
fi

v19_cmd=(
  xvfb-run -a java -jar "$v19_jar"
  -de "$dsn"
  -do "$v19_ses"
  "${router_args[@]}"
)

drc_current_cmd=(
  java -jar "$current_jar"
  -de "$dsn" "$current_ses"
  -drc "$current_drc"
  --gui.enabled=false
  --api_server.enabled=false
  --mcp_server.enabled=false
  --logging.console.level=INFO
)

drc_v19_cmd=(
  java -jar "$current_jar"
  -de "$dsn" "$v19_ses"
  -drc "$v19_drc"
  --gui.enabled=false
  --api_server.enabled=false
  --mcp_server.enabled=false
  --logging.console.level=INFO
)

echo "Running current:"
printf '  %q' "${current_cmd[@]}"
echo
run_with_timeout() {
  local log="$1"
  shift
  set +e
  timeout --kill-after=10s "$process_timeout" "$@" 2>&1 | tee "$log"
  local timeout_rc=${PIPESTATUS[0]}
  set -e
  if [[ "$timeout_rc" -eq 124 || "$timeout_rc" -eq 137 ]]; then
    echo "Command reached external process timeout ($process_timeout); continuing with any output produced." | tee -a "$log"
    return 0
  fi
  return "$timeout_rc"
}

run_with_timeout "$current_log" "${current_cmd[@]}"

echo "Running v1.9:"
printf '  %q' "${v19_cmd[@]}"
echo
run_with_timeout "$v19_log" "${v19_cmd[@]}"

echo "Running DRC on current SES:"
run_with_timeout "$current_drc_log" "${drc_current_cmd[@]}"

echo "Running DRC on v1.9 SES:"
run_with_timeout "$v19_drc_log" "${drc_v19_cmd[@]}"

extract_route_summary() {
  local log="$1"
  grep -E "Auto-routing stage completed|Auto-routing completed|Auto-router phase completed|Pass #[0-9]+:" "$log" \
    | tail -n 1 \
    | sed -E 's/.*score:? ([0-9.]+) \(([0-9]+) unrouted and ([0-9]+) violations\).*/score=\1 unrouted=\2 violations=\3/' \
    | sed -E 's/.*final score: ([0-9.]+).*/score=\1/'
}

extract_drc_summary() {
  local json="$1"
  jq -r '"drc_violations=\(.violations | length) drc_unconnected=\(.unconnected_items | length) quality_score=\(.quality_score // "n/a")"' "$json"
}

extract_drc_csv_fields() {
  local json="$1"
  jq -r '[((.violations // []) | length), ((.unconnected_items // []) | length), (.quality_score // 0)] | @csv' "$json"
}

quality_status() {
  local current="$1"
  local baseline="$2"
  local epsilon="$3"
  awk -F, '
    BEGIN {
      split(ARGV[1], c, ",")
      split(ARGV[2], b, ",")
      epsilon = ARGV[3] + 0
      ARGV[1] = ""
      ARGV[2] = ""
      ARGV[3] = ""
      c_viol = c[1] + 0
      c_unconn = c[2] + 0
      c_score = c[3] + 0
      b_viol = b[1] + 0
      b_unconn = b[2] + 0
      b_score = b[3] + 0
      if (c_unconn < b_unconn) {
        print "better"
      } else if (c_unconn > b_unconn) {
        print "regression"
      } else if (c_viol < b_viol) {
        print "better"
      } else if (c_viol > b_viol) {
        print "regression"
      } else if (c_score + epsilon >= b_score) {
        if (c_score > b_score + epsilon) {
          print "better"
        } else {
          print "equal"
        }
      } else {
        print "regression"
      }
    }' "$current" "$baseline" "$epsilon"
}

echo
echo "Summary"
printf '  current route: %s\n' "$(extract_route_summary "$current_log")"
printf '  v1.9 route:    %s\n' "$(extract_route_summary "$v19_log")"
printf '  current DRC:   %s\n' "$(extract_drc_summary "$current_drc")"
printf '  v1.9 DRC:      %s\n' "$(extract_drc_summary "$v19_drc")"
current_fields="$(extract_drc_csv_fields "$current_drc")"
v19_fields="$(extract_drc_csv_fields "$v19_drc")"
status="$(quality_status "$current_fields" "$v19_fields" "$score_epsilon")"
printf '  quality gate:  %s\n' "$status"
echo
echo "Outputs"
printf '  current SES: %s\n' "$current_ses"
printf '  v1.9 SES:    %s\n' "$v19_ses"
printf '  current DRC: %s\n' "$current_drc"
printf '  v1.9 DRC:    %s\n' "$v19_drc"

if [[ -n "$csv_file" ]]; then
  mkdir -p "$(dirname "$csv_file")"
  if [[ ! -f "$csv_file" ]]; then
    echo "case,current_violations,current_unconnected,current_score,v19_violations,v19_unconnected,v19_score,status" > "$csv_file"
  fi
  echo "${case_name},${current_fields},${v19_fields},${status}" >> "$csv_file"
fi

if [[ "$status" == "regression" && "$fail_on_regression" == "true" ]]; then
  echo "Current router regressed against v1.9 for ${case_name}." >&2
  exit 1
fi

#!/usr/bin/env bash

mode=${1:?Specify sample or report mode}
record=${2:?Specify a record file}

case "$mode" in
  sample)
    set -o pipefail
    # Let writes over the file size limit fail without killing the recorder.
    trap '' XFSZ
    interval=${3:-15}
    [[ $interval =~ ^([0-9]+([.][0-9]+)?|[.][0-9]+)$ && $interval =~ [1-9] ]] || interval=15
    # Keep both ends of an empty pipe open so a timed read can wait without forking.
    exec {timer}<> <(:) || timer=
    while true; do
      TZ=UTC0 printf -v stamp '%(%FT%TZ)T' -1
      # Collect each sample before appending it to the shared file.
      sample=$(
        awk '/^(MemTotal|MemFree|MemAvailable|SwapTotal|SwapFree|Committed_AS):/' /proc/meminfo &&
          LC_ALL=C ps -eww -o pid,ppid,etimes,rss,comm --sort=-rss | awk 'NR <= 9'
      ) || sample='Sample collection failed.'
      # Start a new block even if a previous write ended mid-line.
      printf '\n\n%s\n%s\n' "$stamp" "$sample" >> "$record" || :
      # A timeout returns more than 128. Otherwise use sleep or stop to avoid spinning.
      if [[ -z $timer ]] || { read -r -t "$interval" -u "$timer"; (( $? <= 128 )); }; then
        sleep "$interval" || exit 1
      fi
    done
    ;;
  report)
    echo 'Sample with the lowest available memory:'
    if [[ -r "$record" ]]; then
      # Read one blank-line-delimited sample at a time.
      awk -v RS='' '
        { last = $1 }
        /\nSample collection failed\.$/ { failed++ }
        match($0, /\nMemAvailable:[ \t]+[0-9]+/) {
          split(substr($0, RSTART + 1, RLENGTH - 1), fields)
          available = fields[2] + 0
          if (best == "" || available < lowest) {
            best = $0
            lowest = available
          }
        }
        END {
          print (best == "" ? "No sample contains MemAvailable." : best)
          printf "Samples: %d\nFailed samples: %d\nLast sample: %s\n", NR, failed, (NR ? last : "none")
        }
      ' "$record"
    else
      printf '%s\n' 'No memory record is available.' 'Samples: 0' 'Failed samples: 0' 'Last sample: none'
    fi
    echo 'Kernel out-of-memory records:'
    if kernel_log=$(timeout -k 2s 5s sudo -n dmesg 2>/dev/null); then
      grep -Ei 'out of memory|oom[-_ ]kill|killed process' <<< "$kernel_log" ||
        echo 'Read the kernel log and found no out-of-memory records.'
    else
      printf 'Could not read the kernel log (exit status %d).\n' "$?"
    fi
    exit 0
    ;;
  *)
    echo "Unknown mode: $mode" >&2
    exit 1
    ;;
esac

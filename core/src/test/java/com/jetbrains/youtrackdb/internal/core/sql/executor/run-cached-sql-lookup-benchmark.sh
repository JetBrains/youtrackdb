#!/usr/bin/env bash
# Run from the root of the revision to measure.
set -euo pipefail
if (( $# < 4 )); then
  echo "Usage: $0 CELL MODE ROUTE OUTPUT.json [JMH options]" >&2
  exit 2
fi
cell=$1 mode=$2 route=$3 output=$4
shift 4
case "$cell" in
  FOUND|MISSING|SCAN|RANGE|COMPOSITE|EXTRA) ;;
  *) echo "Unknown cell: $cell" >&2; exit 2 ;;
esac
case "$mode" in
  MEMORY|DISK|FRESH_TX) ;;
  *) echo "Unknown mode: $mode" >&2; exit 2 ;;
esac
case "$route" in
  BASE|CANDIDATE) ;;
  *) echo "Unknown route: $route" >&2; exit 2 ;;
esac

# Pass through settings that preserve one cell, one thread and one measured fork.
jmh_args=()
while (( $# )); do
  case "$1" in
    -wi|-w|-i|-r|-prof|-v|-to|-jvmArgsAppend)
      if (( $# < 2 )); then
        echo "Missing value for $1" >&2
        exit 2
      fi
      jmh_args+=("$1" "$2")
      shift 2
      ;;
    *) echo "Unsupported JMH option: $1" >&2; exit 2 ;;
  esac
done

if [[ -z ${BENCH_CLASSPATH:-} ]]; then
  ./mvnw -pl core -am package dependency:build-classpath -DskipTests \
    -Dmdep.includeScope=test -Dmdep.outputFile=target/cached-sql-lookup.classpath
  dependencies=$(<core/target/cached-sql-lookup.classpath)
  BENCH_CLASSPATH="core/target/test-classes:core/target/classes:$dependencies"
fi

# Keep the core access flags and use the same heap and cache budget for both revisions.
flags=$(python3 - <<'PY'
import shlex
import xml.etree.ElementTree as ET

root = ET.parse("core/pom.xml").getroot()
argline = "".join(root.find("m:properties/m:argLine", {"m": root.tag.split("}")[0][1:]}).itertext())
for flag in shlex.split(argline.replace("${heapSize}", "4096m")):
    if flag != "-ea" and not flag.startswith("-Dyoutrackdb.storage.diskCache.bufferSize="):
        print(flag)
PY
)
mapfile -t vm_flags <<< "$flags"
exec java "${vm_flags[@]}" -da -Dyoutrackdb.storage.diskCache.bufferSize=128 \
  -cp "$BENCH_CLASSPATH" org.openjdk.jmh.Main \
  '^com\.jetbrains\.youtrackdb\.internal\.core\.sql\.executor\.CachedSqlLookupBenchmark\.lookup$' \
  -p "cell=$cell" -p "storageMode=$mode" -p "route=$route" \
  -t 1 -f 1 -wf 0 -bs 1 -wbs 1 -foe true -rf json -rff "$output" "${jmh_args[@]}"

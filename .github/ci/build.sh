#!/usr/bin/env bash
set -euo pipefail
args=(--console=plain --max-workers=2 --stacktrace)
if [[ -n "$CI_NUMBER" ]]; then
  args+=("-PatelierCiNumber=$CI_NUMBER")
fi

if [[ -n "${MINECRAFT:-}" ]]; then
  python3 - "$MINECRAFT" <<'PY'
import json
from pathlib import Path
import sys

mod = json.loads(Path("src/main/resources/fabric.mod.json").read_text(encoding="utf-8"))
if mod["depends"]["minecraft"] != sys.argv[1]:
    raise SystemExit("Minecraft branch and mod metadata do not match")
PY
fi

# Use clean outputs for each supported Axiom release, including a fresh test run.
mkdir -p "$RUNNER_TEMP/verified"
for axiom in 6.2.0 6.2.1; do
  audit=()
  if [[ "$axiom" == 6.2.0 ]]; then
    audit=(-PatelierAudit pmdMain pmdClient)
  fi
  bash ./gradlew "${args[@]}" "-PaxiomVersion=$axiom" clean build "${audit[@]}"
  jars=(build/libs/*.jar)
  [[ ${#jars[@]} == 1 && -f "${jars[0]}" ]]
  python3 .github/ci/verify_jar.py "${jars[0]}" "$CI_NUMBER"
  verified="$RUNNER_TEMP/verified/${jars[0]##*/}"
  if [[ "$axiom" == 6.2.0 ]]; then
    cp "${jars[0]}" "$verified"
  else
    cmp "$verified" "${jars[0]}"
  fi
done

#!/usr/bin/env bash
set -euo pipefail

# Read published releases, not tags alone. A failed upload must never advance the baseline.
last=$(gh api --paginate "repos/$GITHUB_REPOSITORY/releases?per_page=100" \
  --jq '.[] | select(.prerelease and (.draft | not) and (.tag_name | test("^ci-[0-9]+$"))) | .tag_name' \
  | sort -V | tail -n 1)

if [[ -n "$last" ]]; then
  if git diff --quiet "refs/tags/$last^{commit}" HEAD -- \
    src config gradle build.gradle settings.gradle gradle.properties gradlew gradlew.bat; then
    echo "No build inputs changed since $last" | tee -a "$GITHUB_STEP_SUMMARY"
    echo "changed=false" >> "$GITHUB_OUTPUT"
    exit 0
  else
    status=$?
    if (( status != 1 )); then exit "$status"; fi
  fi
fi
echo "Build inputs changed since ${last:-the initial checkout}" | tee -a "$GITHUB_STEP_SUMMARY"
echo "changed=true" >> "$GITHUB_OUTPUT"

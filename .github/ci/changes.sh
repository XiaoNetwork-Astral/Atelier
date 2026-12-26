#!/usr/bin/env bash
set -euo pipefail

# A removed or not-yet-published branch has no nightly target.
[[ "$MINECRAFT" =~ ^[0-9]+(\.[0-9]+)+$ ]]
ref="refs/remotes/origin/mc/$MINECRAFT"
if ! git show-ref --verify --quiet "$ref"; then
  echo "Branch mc/$MINECRAFT does not exist, skipping" >> "$GITHUB_STEP_SUMMARY"
  echo "changed=false" >> "$GITHUB_OUTPUT"
  exit 0
fi
revision=$(git rev-parse "$ref^{commit}")
echo "revision=$revision" >> "$GITHUB_OUTPUT"

# Only published releases count. Each version has a separate sequence of baselines.
releases=$(gh api --paginate "repos/$GITHUB_REPOSITORY/releases?per_page=100" \
  --jq '.[] | select(.prerelease and (.draft | not)) | .tag_name')
prefix="ci-mc$MINECRAFT-"
last=$(awk -v prefix="$prefix" 'index($0, prefix) == 1 && substr($0, length(prefix) + 1) ~ /^[0-9]+$/' \
  <<<"$releases" | sort -V | tail -n 1)
# A workflow rerun keeps its original number. Never reuse a published tag or publish out of order.
if [[ -n "$last" ]]; then
  published=${last#"$prefix"}
  if (( 10#$published >= GITHUB_RUN_NUMBER )); then
    echo "Run $GITHUB_RUN_NUMBER is covered by $last. Start a new run for later commits." >> "$GITHUB_STEP_SUMMARY"
    echo "changed=false" >> "$GITHUB_OUTPUT"
    exit 0
  fi
fi

if [[ -z "$last" && "$MINECRAFT" == "1.21.8" ]]; then
  last=$(awk '/^ci-[0-9]+$/' <<<"$releases" | sort -V | tail -n 1)
fi

if [[ -n "$last" ]]; then
  if git diff --quiet "refs/tags/$last^{commit}" "$revision" -- \
    src config gradle build.gradle settings.gradle gradle.properties gradlew gradlew.bat; then
    echo "No build inputs changed since $last" >> "$GITHUB_STEP_SUMMARY"
    echo "changed=false" >> "$GITHUB_OUTPUT"
    exit 0
  else
    status=$?
    if (( status != 1 )); then exit "$status"; fi
  fi
fi
echo "Build inputs changed since ${last:-the initial checkout}" >> "$GITHUB_STEP_SUMMARY"
echo "changed=true" >> "$GITHUB_OUTPUT"

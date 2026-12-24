#!/usr/bin/env bash
set -euo pipefail

# Verify the launchers, distribution URL and checksum before invoking Gradle.
sha256sum --check <<'CHECKSUMS'
a5a5c199ba02189ae8c46a334223371a20599d9c298ef65e7540ede4a3f72d59  gradlew
f17917f8dbe61182b149273ee78090fec1197442c3f38276af907bfa5190db16  gradlew.bat
3b8a25775a69158b5ad2b1d17a80a88dc7b40a352a73eb27d06c612a7ce68e98  gradle/wrapper/gradle-wrapper.jar
62779c1edca4389b50577428c5cab724a2ddd3ea4cac0685ce48bab709cce6c6  gradle/wrapper/gradle-wrapper.properties
CHECKSUMS

install_tool() {
  local url=$1 digest=$2 name=$3
  local archive="$RUNNER_TEMP/$name.tar.gz"
  curl --proto '=https' --fail --silent --show-error --location --retry 3 "$url" -o "$archive"
  printf '%s  %s\n' "$digest" "$archive" | sha256sum --check
  tar -xzf "$archive" -C "$RUNNER_TEMP" "$name"
}

install_tool https://github.com/rhysd/actionlint/releases/download/v1.7.12/actionlint_1.7.12_linux_amd64.tar.gz \
  8aca8db96f1b94770f1b0d72b6dddcb1ebb8123cb3712530b08cc387b349a3d8 actionlint
install_tool https://github.com/gitleaks/gitleaks/releases/download/v8.30.1/gitleaks_8.30.1_linux_x64.tar.gz \
  551f6fc83ea457d62a0d98237cbad105af8d557003051f41f3e7ca7b3f2470eb gitleaks

"$RUNNER_TEMP/actionlint" .github/workflows/*.yml
shellcheck .github/ci/*.sh
flags=(--redact=100 --no-banner --no-color --ignore-gitleaks-allow)
"$RUNNER_TEMP/gitleaks" dir "${flags[@]}" .
# Include intermediate commits even if the secret was removed before the push.
if [[ "$GITHUB_EVENT_NAME" == push || "$GITHUB_EVENT_NAME" == pull_request ]]; then
  range=HEAD
  if [[ "$BASE_SHA" =~ ^[0-9a-f]+$ ]] && git cat-file -e "$BASE_SHA^{commit}" 2>/dev/null; then
    range="$BASE_SHA..HEAD"
  fi
  "$RUNNER_TEMP/gitleaks" git "${flags[@]}" --log-opts="$range" .
fi

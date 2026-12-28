#!/usr/bin/env bash
# Release notes: the "Release-note:" lines of all commits since the last release, or their titles when there are none.
set -euo pipefail
last=$(git describe --tags --abbrev=0 --match 'v*' 2> /dev/null || true)
range=${last:+$last..}HEAD
notes=$(git log "$range" --format=%B | sed -n 's/^Release-note:[[:space:]]*/- /p' | awk '!seen[$0]++')
[ -n "$notes" ] || notes=$(git log "$range" -30 --no-merges --format='- %s')
printf '%s\n\n' "$notes"
cat <<'T'
**Which file?** `arm64-v8a` fits nearly every phone from the last eight years. If it does not install, take `universal`.
Updating from an earlier version keeps all settings and recordings.
T

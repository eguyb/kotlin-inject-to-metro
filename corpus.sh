#!/usr/bin/env bash
# Runs every rule over snapshots (commits or tags) of a git repository and checks, for each one:
#   - the codemod exits cleanly (no unsupported pattern),
#   - no kotlin-inject import is left,
#   - a second run changes nothing.
# Sources are only rewritten, not compiled: old snapshots need their own toolchains.
#
# Usage: corpus.sh <git repo> <ref> [ref ...]
# Example, the kotlin-inject era of Tivi, 0.6.1 (Feb 2023) through 0.7.2 (Nov 2024):
#   corpus.sh ~/src/tivi 3b86d9682 v0.9.0 v0.9.7 v1.0.0-rc01 v1.0.0-rc03 v1.0.0 a0c62c2c7
set -euo pipefail

if [ $# -lt 2 ]; then
  echo "Usage: $0 <git repo> <ref> [ref ...]" >&2
  exit 2
fi
repo="$1"
shift
refs=("$@")

root="$(cd "$(dirname "$0")" && pwd)"
(cd "$root" && ./gradlew -q installDist)
bin="$root/build/install/metro-codemod/bin/metro-codemod"

work="$(mktemp -d)"
trap 'rm -rf "${work:?}"' EXIT

failed=0
for ref in "${refs[@]}"; do
  dir="$work/$ref"
  mkdir -p "$dir"
  git -C "$repo" archive "$ref" | tar -x -C "$dir"
  if ! "$bin" "$dir" > "$work/$ref.log" 2>&1; then
    echo "FAIL $ref: $(grep -m1 '^error' "$work/$ref.log")"
    failed=1
    continue
  fi
  left=$({ grep -rl --include='*.kt' 'me\.tatarka' "$dir" || true; } | wc -l | tr -d ' ')
  again=$({ "$bin" "$dir" || true; } | { grep -cE ': [1-9][0-9]* file' || true; })
  summary=$({ grep -E '^[a-z-]+: [0-9]+ file' "$work/$ref.log" || true; } | sed -E 's/ file\(s\)//' | tr '\n' ' ')
  if [ "$left" != 0 ] || [ "$again" != 0 ]; then
    echo "FAIL $ref: $left files still import kotlin-inject; $again rules changed files on a second run"
    failed=1
  else
    echo "ok   $ref: $summary"
  fi
done
exit $failed

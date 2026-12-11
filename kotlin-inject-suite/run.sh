#!/usr/bin/env bash
# Runs kotlin-inject's own integration tests through the codemod, then compiles them with Metro
# (kotlin-inject interop) and runs their tests. Each test file is one case: its test, the source file
# it covers, and the shared models.
#
# Usage (from the repo root): tools/metro-codemod/kotlin-inject-suite/run.sh [TestName ...]
#   KI_DIR=<kotlin-inject checkout>  use a local checkout instead of cloning v0.9.0
#
# Prints one line per case:
#   PASS      converted, compiled with Metro, and kotlin-inject's assertions pass
#   CODEMOD   the codemod stopped on a pattern it doesn't convert (the first message is shown)
#   COMPILE   Metro or Kotlin rejected the converted code
#   TESTFAIL  compiled, but behaves differently from kotlin-inject
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(git -C "$here" rev-parse --show-toplevel)"
out="$(mktemp -d)"
if [ -z "${KI_DIR:-}" ]; then
  KI_DIR="$out/kotlin-inject"
  git clone -q --depth 1 --branch v0.9.0 https://github.com/evant/kotlin-inject.git "$KI_DIR"
fi
(cd "$repo" && ./gradlew -q -p tools/metro-codemod installDist)
bin="$repo/tools/metro-codemod/build/install/metro-codemod/bin/metro-codemod"
rules="unsupported-patterns,provides-return-type,unique-provides-names,assisted-factory,component-factory,abstract-provides,inject-function,typealias-qualifier"

ki="$KI_DIR/integration-tests"
pkg=me/tatarka/inject/test
main="$ki/common/src/main/kotlin/$pkg"
tests=("$@")
[ ${#tests[@]} -eq 0 ] && tests=($(ls "$ki/common-test/src/test/kotlin/$pkg" | sed 's/\.kt$//'))
mkdir -p "$out/work" "$out/logs"
for t in "${tests[@]}"; do
  stem="${t%Test}"
  dir="$out/work/$t"
  mkdir -p "$dir/main/module" "$dir/test"
  cp "$ki/module/src/commonMain/kotlin/$pkg/module/"*.kt "$dir/main/module/"
  cp "$main/Models.kt" "$dir/main/"
  case "$stem" in
    Qualifier) cp "$main/Qualifier.kt" "$main/QualifierComponents.kt" "$main/Scope.kt" "$dir/main/" ;;
    OptIn) cp "$main/OptInFile.kt" "$dir/main/" ;;
    ComplexCycle) cp "$main/ComplexCycleComponent.kt" "$dir/main/" ;;
    *) [ -f "$main/$stem.kt" ] && cp "$main/$stem.kt" "$dir/main/" ;;
  esac
  cp "$ki/common-test/src/test/kotlin/$pkg/$t.kt" "$dir/test/"
  # The different-package file is shared, but only some cases use it.
  grep -rqE "test\.different|DifferentPackage|MyObject" "$dir" && cp "$main/different/"*.kt "$dir/main/"

  if ! "$bin" "$dir" --rules "$rules" > "$out/logs/$t.codemod.log" 2>&1; then
    echo "CODEMOD   $t: $(grep -m1 -A1 '^error' "$out/logs/$t.codemod.log" | tail -1 | sed "s|$dir/||" | cut -c1-180)"
    continue
  fi
  rm -rf "$here/build/test-results"
  (cd "$repo" && ./gradlew -q --console=plain -p "$here" test -Pcase="$dir" > "$out/logs/$t.gradle.log" 2>&1)
  status=$?
  cp -R "$here/build/test-results/test" "$out/logs/$t.results" 2>/dev/null
  if [ $status -eq 0 ]; then
    echo "PASS      $t"
  elif grep -q '^e: ' "$out/logs/$t.gradle.log"; then
    echo "COMPILE   $t: $(grep -m1 '^e: ' "$out/logs/$t.gradle.log" | sed -E 's|^e: file://[^ ]*/||' | cut -c1-180)"
  else
    failed=$(grep -ho 'failures="[0-9]*"' "$out/logs/$t.results/"*.xml 2>/dev/null | tr -dc '0-9\n' | paste -sd+ - | bc)
    echo "TESTFAIL  $t: ${failed:-?} test(s) fail"
  fi
done
echo "Logs and converted sources: $out"

#!/usr/bin/env bash
# Nightly live tests (#189): a live test that skips itself leaves Gradle green. Fail unless at least one test of the
# given class actually ran (was not skipped), so a green run is never a silent skip.
# Usage: require-live-tests-ran.sh <test-results-dir> <test-class-simple-name>
set -euo pipefail

dir="${1:?test results dir}"
cls="${2:?test class simple name}"
shopt -s nullglob
files=("$dir"/TEST-*."$cls".xml)
if [[ ${#files[@]} -eq 0 ]]; then
    echo "::error title=Live tests did not run::No result file for $cls in $dir."
    exit 1
fi
tests=0
skipped=0
for f in "${files[@]}"; do
    t="$(grep -o '<testsuite [^>]*' "$f" | grep -o ' tests="[0-9]*"' | grep -o '[0-9]*' | head -n1)"
    s="$(grep -o '<testsuite [^>]*' "$f" | grep -o ' skipped="[0-9]*"' | grep -o '[0-9]*' | head -n1)"
    tests=$((tests + ${t:-0}))
    skipped=$((skipped + ${s:-0}))
done
if (( tests == 0 || skipped >= tests )); then
    echo "::error title=Live tests skipped::$cls ran $tests test(s), $skipped skipped: the credentials did not reach the tests."
    exit 1
fi
echo "$cls: $((tests - skipped)) of $tests test(s) ran."

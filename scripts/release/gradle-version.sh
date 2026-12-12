#!/usr/bin/env bash
# gradle-version.sh: print the project version that core/build.gradle.kts sets inside its top-level `allprojects {}`.
#   scripts/release/gradle-version.sh core/build.gradle.kts
#   git show <rev>:core/build.gradle.kts | scripts/release/gradle-version.sh
#
# The one parser of that line: scripts/release/preflight.sh (before tagging) and the first step of
# .github/workflows/release.yml (after checkout) both call it, so the two cannot read the version differently.
# It looks for exactly one `version = "..."` at the first brace level of `allprojects {`. None, or more than
# one, is an error (exit 1, message on stderr): the caller must not guess. Line comments are ignored when
# counting braces; CRLF input is accepted.
set -eu

if [ $# -gt 1 ]; then
    echo "usage: $0 [build.gradle.kts]   (reads standard input without an argument)" >&2
    exit 2
fi
if [ $# -eq 1 ] && [ ! -f "$1" ]; then
    echo "gradle-version.sh: no such file: $1" >&2
    exit 1
fi

# awk prints the versions it found, one per line; the shell decides whether that is exactly one.
found=$(awk '
    { sub(/\r$/, "") }
    {
        line = $0
        sub(/\/\/.*/, "", line)
        if (depth == 0 && line ~ /^[ \t]*allprojects[ \t]*\{/) { inside = 1 }
        if (inside && depth == 1 && line ~ /^[ \t]*version[ \t]*=[ \t]*"[^"]*"[ \t]*$/) {
            v = line
            sub(/^[^"]*"/, "", v)
            sub(/".*$/, "", v)
            print v
        }
        opens = gsub(/\{/, "{", line)
        closes = gsub(/\}/, "}", line)
        depth += opens - closes
        if (inside && depth == 0) { inside = 0 }
    }
' "${1:--}")

count=$(printf '%s' "$found" | grep -c . || true)
if [ "$count" -ne 1 ]; then
    echo "gradle-version.sh: expected one version = \"...\" inside allprojects {}, found $count" >&2
    exit 1
fi
printf '%s\n' "$found"

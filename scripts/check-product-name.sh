#!/usr/bin/env bash
# check-product-name.sh: the product-name ratchet of the rename to Universal Drive (#1480, #1461).
#
#   scripts/check-product-name.sh              fail when the tracked files hold more product-name strings than the baseline
#   scripts/check-product-name.sh --base REF   the same, against the baseline as it is at REF (CI: the pull request's base)
#   scripts/check-product-name.sh --lower      rewrite the baseline to the current counts; refused when the total grew
#   scripts/check-product-name.sh --list       print every counted line (path:line: text), to find what to rename
#
# Counted: every "unidrive", in any case (UniDrive, Unidrive, UNIDRIVE, ...), in a tracked text file, after the
# allow-list below has taken out the names that stay by decision. The baseline (scripts/product-name-baseline.txt)
# records the count per file; the check fails when the total exceeds the baseline's total, and then prints the files
# above their recorded count. The total may only go down: after a rename lowers it, run --lower and commit the baseline.
# A legitimate new name of an allowed kind (a frozen name, a directory, an env var ...) belongs in ALLOWED, not in the
# baseline.
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"
BASELINE=scripts/product-name-baseline.txt

# Files not counted at all: history (dated records keep the name they were written with), tests (never shipped or
# shown; their expectations follow the main sources, which are counted), the frozen names, and the ratchet's own files.
EXCLUDED=(
  ':(exclude,glob)**/CHANGELOG*'
  ':(exclude,glob)docs/dev/**'
  ':(exclude,glob)docs/adr/**'
  ':(exclude,glob)docs/audits/**'
  ':(exclude,glob)docs/benchmarks/**'
  ':(exclude)site/releases/index.html'
  ':(exclude,glob)**/src/test/**'
  ':(exclude,glob)**/src/testFixtures/**'
  ':(exclude,glob)**/FrozenNames*.kt'
  ':(exclude)scripts/check-product-name.sh'
  ':(exclude)scripts/test-check-product-name.sh'
  ":(exclude)$BASELINE"
)

# Names that stay (decided 2026-12-12, #1461): taken out of each line before counting. POSIX extended regular
# expressions, case-sensitive, applied in this order.
ALLOWED=(
  # the Java package and the Gradle group (also as a path), and the root project's name
  'org[./]krost[./]unidrive[A-Za-z0-9_.-]*'
  'rootProject\.name = "unidrive"'
  # repository references: gkrost/unidrive-cli#NNN, URLs, the sibling repositories; links to the history files
  'gkrost/unidrive[A-Za-z0-9_-]*'
  'docs/dev/[^[:space:]"`)]*'
  # environment variables
  'UNIDRIVE_[A-Z0-9_]*'
  # the frozen names (core/app/core/src/main/kotlin/org/krost/unidrive/FrozenNames.kt)
  'unidrive-xtra(-tink| aes-gcm-sym)'
  'unidrive[/:]credential-seal'
  'unidrive-(dpapi|keyed|secret-service|keychain)-v1'
  'unidrive-ipc(-v2)?'
  'unidrive-presence-v1'
  'unidrive-[^[:space:]"`/]*\.sock'
  'unidrive-sha256-v1'
  '\.unidrive\.ignore'
  '\.unidrive-[a-z-]*'
  'unidrive-tmp'
  'unidrive-(vault|xtra)-pass'
  'unidrive[.-][^[:space:]"`/]*\.log'
  'unidrive:(trash|backups|view)'
  'unidrive-scope-v1'
  'unidrive-stream:'
  'unidrive\.vbs'
  'unidrive-watch\.cmd'
  'unidrive/(hydration|ignore-rules)'
  'unidrive\.(client\.version|secret-service|aot|jsa)'
  'unidrive-(cli|win)'
  # the domain (and its mail addresses)
  'unidrive\.krost\.org'
  # the command: quoted, with an option, or with a subcommand ("run `unidrive vault init`"), and the installed launcher
  "[\"'\`]unidrive[\"'\`]"
  'unidrive --?[A-Za-z]'
  'unidrive (auth|autostart|backup|logout|sync|mount|daemon|refresh|apply|sweep|status|verify|doctor|get|ls|free|pin|unpin|quota|log|profile|vault|xtra|conflicts|pending|scope|relocate|share|trash|rm|dedupe|versions|migrate|ts)'
  "[\"']unidrive: "
  '/bin/unidrive'
  'unidrive\*\.(jar|service)'
  # jar and asset names, the launchers, the Linux mount's binary
  'unidrive-[^[:space:]"`/]*\.(jar|asc|sha256|bom\.json)'
  'unidrive\.(jar|sh|ps1|cmd)'
  'unidrive-releases\.gpg'
  'unidrive-mount'
  # the systemd units, kept as aliases after their rename (#1484)
  'unidrive(@[^[:space:]"`/]*)?\.service'
  # directories
  '\.(config|cache)/unidrive'
  '\.local/(share|lib|bin|state)/unidrive'
  '[Aa][Pp][Pp][Dd][Aa][Tt][Aa]%?[\\/]+unidrive'
  '/usr/lib/unidrive'
  '(~|%h)/unidrive/'
  # internal code identifiers (camelCase, snake_case, dotted keys), which may stay
  'unidrive\.[a-z][A-Za-z]*'
  '[A-Za-z0-9_]+[Uu]nidrive[A-Za-z0-9_]*'
  '[Uu]nidrive[A-Z0-9_][A-Za-z0-9_]*'
)

usage() { sed -n '2,8p' "$0" >&2; exit 2; }

mode=check
base=
while (($#)); do
  case "$1" in
    --lower) mode=lower ;;
    --list) mode=list ;;
    --base) base=${2:?--base needs a git ref}; shift ;;
    *) usage ;;
  esac
  shift
done

# Prints "<count> <path>" for every file with a counted name, sorted by path; with $1 = list, the counted lines instead.
measure() {
  git grep -I -i -n -z -e unidrive -- . "${EXCLUDED[@]}" | tr '\0' '\t' |
    awk -F '\t' -v mode="${1:-count}" '
      FNR == NR { allowed[++n] = $0; next }
      {
        path = $1; line = $2
        text = substr($0, length(path) + length(line) + 3)
        for (i = 1; i <= n; i++) gsub(allowed[i], "~", text)
        c = gsub(/[Uu][Nn][Ii][Dd][Rr][Ii][Vv][Ee]/, "&", text)
        if (c == 0) next
        if (mode == "list") print path ":" line ": " text
        else counts[path] += c
      }
      END { if (mode != "list") for (p in counts) print counts[p], p }
    ' <(printf '%s\n' "${ALLOWED[@]}") - |
    LC_ALL=C sort -k2
}

total() { awk '!/^#/ && NF == 2 { t += $1 } END { print t + 0 }'; }

if [[ $mode == list ]]; then
  measure list
  exit 0
fi

current=$(measure)
now=$(total <<< "$current")

if [[ -n $base ]]; then
  recorded=$(git show "$base:$BASELINE" 2>/dev/null) || {
    echo "check-product-name: no $BASELINE at $base; checking against the working tree's baseline" >&2
    recorded=$(< "$BASELINE")
  }
else
  recorded=$(< "$BASELINE")
fi
allowed_total=$(total <<< "$recorded")

if [[ $mode == lower ]]; then
  if ((now > allowed_total)); then
    echo "check-product-name: $now product-name strings, baseline $allowed_total; the baseline is never raised" >&2
    exit 1
  fi
  {
    echo "# Product-name strings per file, counted by scripts/check-product-name.sh (#1480). Only goes down:"
    echo "# rewrite it with scripts/check-product-name.sh --lower after a rename lowered the count."
    printf '%s\n' "$current"
  } > "$BASELINE"
  echo "check-product-name: baseline lowered from $allowed_total to $now"
  exit 0
fi

if ((now > allowed_total)); then
  echo "check-product-name: $now product-name strings (UniDrive/unidrive) in tracked files, baseline $allowed_total (#1480)." >&2
  echo "Files above their recorded count (now, recorded, path):" >&2
  awk 'FNR == NR { if (!/^#/ && NF == 2) rec[$2] = $1; next } $1 > rec[$2] + 0 { printf "  %5d %5d  %s\n", $1, rec[$2] + 0, $2 }' \
    <(printf '%s\n' "$recorded") <(printf '%s\n' "$current") >&2
  echo "Use the product name (ProductNames.PRODUCT_NAME in code), or add a name that stays by decision to ALLOWED in $0." >&2
  echo "scripts/check-product-name.sh --list shows every counted line." >&2
  exit 1
fi
if ((now < allowed_total)); then
  echo "check-product-name: $now product-name strings, baseline $allowed_total; lock the gain in with scripts/check-product-name.sh --lower"
else
  echo "check-product-name: $now product-name strings, at the baseline"
fi

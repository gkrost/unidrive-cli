#!/usr/bin/env bash
# test-preflight.sh: tests of preflight.sh and gradle-version.sh against a throwaway clone and a fake origin. Exit 0
# when every case passes.
#   bash scripts/release/test-preflight.sh
#
# Every preflight case gets a fresh fixture: a bare "origin" whose main holds core/build.gradle.kts at 0.0.7, and a
# clone of it. Each refusal is checked for its exit code and its message, the success path for the printed commands
# and for creating no tag anywhere.
set -u

here=$(cd "$(dirname "$0")" && pwd)
preflight="$here/preflight.sh"
parser="$here/gradle-version.sh"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0
ok() { pass=$((pass + 1)); echo "ok   $1"; }
bad() { fail=$((fail + 1)); echo "FAIL $1: $2"; }

# expect <name> <wanted exit code> <output> <actual exit code> <grep -E pattern>...: every pattern must match.
expect() {
    name=$1 want=$2 out=$3 got=$4
    shift 4
    if [ "$got" != "$want" ]; then
        bad "$name" "exit $got, wanted $want; output: $out"
        return
    fi
    for p in "$@"; do
        if ! printf '%s\n' "$out" | grep -Eq -- "$p"; then
            bad "$name" "no line matches '$p'; output: $out"
            return
        fi
    done
    ok "$name"
}

build_file() { # build_file <version>: a build script shaped like core/build.gradle.kts
    cat <<EOF
plugins {
    kotlin("jvm") version libs.versions.kotlin.get() apply false
}

// a comment with a brace { that must not count
allprojects {
    group = "org.example"
    // The release workflow publishes the artifacts when the matching tag is pushed.
    version = "$1"

    repositories {
        mavenCentral()
    }
}
EOF
}

n=0
fixture() { # fixture: fresh origin + clone at version 0.0.7; sets $repo and $origin
    n=$((n + 1))
    origin="$tmp/f$n/origin.git"
    repo="$tmp/f$n/clone"
    git init -q --bare -b main "$origin"
    git init -q -b main "$repo"
    git -C "$repo" config user.email t@example.com
    git -C "$repo" config user.name t
    git -C "$repo" config commit.gpgsign false
    git -C "$repo" config tag.gpgsign false
    mkdir -p "$repo/core"
    build_file 0.0.7 > "$repo/core/build.gradle.kts"
    echo readme > "$repo/README.md"
    git -C "$repo" add .
    git -C "$repo" commit -qm base
    git -C "$repo" remote add origin "$origin"
    git -C "$repo" push -q origin HEAD:refs/heads/main
    git -C "$repo" fetch -q origin
}
run() { (cd "$repo/core" && bash "$preflight" "$@") 2>&1; } # from a sub-directory: the script finds the top itself

# --- gradle-version.sh -----------------------------------------------------------------------------------------------

build_file 1.2.3 > "$tmp/b.kts"
out=$(bash "$parser" "$tmp/b.kts" 2>&1); expect "parser reads the version inside allprojects" 0 "$out" $? '^1\.2\.3$'
out=$(bash "$parser" < "$tmp/b.kts" 2>&1); expect "parser reads standard input" 0 "$out" $? '^1\.2\.3$'
sed 's/$/\r/' "$tmp/b.kts" > "$tmp/crlf.kts"
out=$(bash "$parser" "$tmp/crlf.kts" 2>&1); expect "parser accepts CRLF" 0 "$out" $? '^1\.2\.3$'

{ echo 'version = "9.9.9"'; echo 'subprojects {'; echo '    version = "8.8.8"'; echo '}'; build_file 1.2.3; } > "$tmp/other.kts"
out=$(bash "$parser" "$tmp/other.kts" 2>&1)
expect "parser ignores a version outside allprojects" 0 "$out" $? '^1\.2\.3$'

{ echo 'allprojects {'; echo '    tasks.register("x") {'; echo '        version = "7.7.7"'; echo '    }'; echo '    version = "1.2.3"'; echo '}'; } > "$tmp/nested.kts"
out=$(bash "$parser" "$tmp/nested.kts" 2>&1)
expect "parser ignores a version nested deeper inside allprojects" 0 "$out" $? '^1\.2\.3$'

{ echo 'allprojects {'; echo '    // version = "6.6.6"'; echo '    version = "1.2.3"'; echo '}'; } > "$tmp/commented.kts"
out=$(bash "$parser" "$tmp/commented.kts" 2>&1)
expect "parser ignores a commented-out version" 0 "$out" $? '^1\.2\.3$'

printf 'allprojects {\n    group = "x"\n}\n' > "$tmp/none.kts"
out=$(bash "$parser" "$tmp/none.kts" 2>&1); expect "parser refuses a file without the version" 1 "$out" $? 'found 0'
{ build_file 1.2.3; build_file 1.2.4; } > "$tmp/two.kts"
out=$(bash "$parser" "$tmp/two.kts" 2>&1); expect "parser refuses two versions" 1 "$out" $? 'found 2'
out=$(bash "$parser" "$tmp/missing.kts" 2>&1); expect "parser refuses a missing file" 1 "$out" $? 'no such file'

real="$here/../../core/build.gradle.kts"
out=$(bash "$parser" "$real" 2>&1)
expect "parser reads this repository's core/build.gradle.kts" 0 "$out" $? '^[0-9]+\.[0-9]+\.[0-9]+$'

# --- preflight.sh: usage -------------------------------------------------------------------------------------------

fixture
out=$(run --help); expect "--help prints the usage and the tag rule" 0 "$out" $? '^usage: ' 'never moved'
out=$(run); expect "no tag is a usage error" 2 "$out" $? 'no tag given'
for t in 0.0.7 v0.0 v0.0.7-rc1 v0.0.07 V0.0.7 'v0.0.7 ' v0.0.7.1; do
    out=$(run "$t"); expect "'$t' is not vMAJOR.MINOR.PATCH" 2 "$out" $? 'is not vMAJOR\.MINOR\.PATCH'
done
out=$(run v0.0.7 v0.0.8); expect "two tags are a usage error" 2 "$out" $? 'one tag only'
out=$(run --bogus v0.0.7); expect "an unknown option is a usage error" 2 "$out" $? 'unknown option: --bogus'
out=$(run v0.0.7 --commit); expect "--commit without a revision is a usage error" 2 "$out" $? '--commit needs a revision'

# --- preflight.sh: refusals ----------------------------------------------------------------------------------------

fixture
out=$(run v0.0.8)
expect "refuses when core/build.gradle.kts says another version (and prints both)" 1 "$out" $? \
    'says version 0\.0\.7, the tag says 0\.0\.8' 'no tag was created'

fixture
git -C "$repo" tag v0.0.7
out=$(run v0.0.7); expect "refuses a tag that exists locally" 1 "$out" $? 'v0\.0\.7 already exists locally'

fixture
git -C "$repo" tag -a v0.0.7 -m v0.0.7
git -C "$repo" push -q origin v0.0.7
git -C "$repo" tag -d v0.0.7 >/dev/null
out=$(run v0.0.7); expect "refuses a tag that exists on origin only" 1 "$out" $? 'v0\.0\.7 already exists on origin' 'never moved'

fixture
echo local > "$repo/local.txt"
git -C "$repo" add local.txt
git -C "$repo" commit -qm "not pushed"
head=$(git -C "$repo" rev-parse HEAD)
main=$(git -C "$repo" rev-parse origin/main)
out=$(run --commit HEAD v0.0.7)
expect "refuses a commit not reachable from origin/main (prints both)" 1 "$out" $? \
    "commit $head is not reachable from origin/main \\($main\\)"

fixture
old=$(git -C "$repo" rev-parse HEAD)
echo later > "$repo/later.txt"
git -C "$repo" add later.txt
git -C "$repo" commit -qm "merged after"
# Pushed, then the clone is set back as if it had never seen the push: origin/main is stale until the preflight's
# own fetch.
git -C "$repo" push -q origin HEAD:refs/heads/main
git -C "$repo" reset -q --hard "$old"
git -C "$repo" update-ref refs/remotes/origin/main "$old"
new=$(git -C "$origin" rev-parse main)
out=$(run --commit "$old" v0.0.7)
expect "fetches and refuses a commit origin/main has moved past (prints both)" 1 "$out" $? \
    "origin/main \\($new\\) has moved past commit $old: 1 commit\\(s\\) later"
out=$(run v0.0.7)
expect "the default commit is origin/main after the fetch, not the stale one" 0 "$out" $? "git tag -a v0\\.0\\.7 $new"

fixture
echo dirty >> "$repo/README.md"
out=$(run --commit HEAD v0.0.7)
expect "refuses --commit HEAD with uncommitted changes" 1 "$out" $? 'uncommitted changes'
out=$(run v0.0.7)
expect "does not look at the work tree without --commit" 0 "$out" $? '^preflight: ok'

fixture
echo untracked > "$repo/untracked.txt"
out=$(run --commit HEAD v0.0.7)
expect "an untracked file does not count as a dirty tree" 0 "$out" $? '^preflight: ok'

fixture
git -C "$repo" tag v0.0.8
out=$(run v0.0.8)
expect "lists every reason at once" 1 "$out" $? 'says version 0\.0\.7' 'already exists locally' '2 reason\(s\)'

fixture
git -C "$repo" remote set-url origin "$tmp/f$n/nowhere.git"
out=$(run v0.0.7); expect "refuses when origin cannot be fetched" 1 "$out" $? 'could not fetch main from origin'

fixture
out=$(run --commit no-such-rev v0.0.7); expect "refuses a revision that is not a commit" 1 "$out" $? "'no-such-rev' is not a commit"

# --- preflight.sh: success -----------------------------------------------------------------------------------------

fixture
main=$(git -C "$repo" rev-parse origin/main)
out=$(run v0.0.7)
expect "success prints the tag and push commands" 0 "$out" $? \
    "^preflight: ok: v0\\.0\\.7 on $main \\(origin/main\\)" \
    "^  git tag -a v0\\.0\\.7 $main -m \"v0\\.0\\.7\"\$" \
    '^  git push origin v0\.0\.7$'
if [ -z "$(git -C "$repo" tag -l)" ] && [ -z "$(git -C "$origin" tag -l)" ]; then
    ok "success creates no tag, locally or on origin"
else
    bad "success creates no tag, locally or on origin" "tags: $(git -C "$repo" tag -l) / $(git -C "$origin" tag -l)"
fi
out=$(run --commit HEAD v0.0.7); expect "success with --commit HEAD on a clean tree" 0 "$out" $? "git tag -a v0\\.0\\.7 $main"
out=$(run --commit="$main" v0.0.7); expect "success with --commit=<sha>" 0 "$out" $? "git tag -a v0\\.0\\.7 $main"

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]

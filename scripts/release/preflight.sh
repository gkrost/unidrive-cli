#!/usr/bin/env bash
# preflight.sh: check a release tag before it is created and pushed. It never tags; on success it prints the commands.
#   scripts/release/preflight.sh v0.0.7
#   scripts/release/preflight.sh --commit HEAD v0.0.7
# Run it from any directory inside a clone whose `origin` is this repository. See --help.
set -u

here=$(cd "$(dirname "$0")" && pwd)
parser="$here/gradle-version.sh"
build_file=core/build.gradle.kts

usage() {
    cat <<'EOF'
usage: scripts/release/preflight.sh [--commit <rev>] vMAJOR.MINOR.PATCH

Checks a release tag before you create and push it. It fetches origin's main and refuses
(exit 1, every reason listed) when:
  - core/build.gradle.kts at the commit to tag sets another version than the tag;
  - the tag already exists locally or on origin (git ls-remote);
  - the commit is not reachable from origin/main, or origin/main has moved past it;
  - --commit names the checked-out HEAD and tracked files have uncommitted changes
    (untracked files are not counted).
A tag that is not vMAJOR.MINOR.PATCH, or a wrong option, is a usage error (exit 2).

On success it prints the `git tag -a` and `git push origin <tag>` lines to run. It creates
no tag and pushes nothing. Its only change is updating refs/remotes/origin/main.

options:
  --commit <rev>  the commit to tag (default: origin/main, after the fetch)
  -h, --help      this text

A published tag is never moved. When a pushed tag points at the wrong commit, bump the
version in core/build.gradle.kts in a pull request and tag the next patch.
EOF
}

die_usage() {
    echo "preflight: $1" >&2
    echo "run with --help for the usage" >&2
    exit 2
}

rev=
rev_given=0
tag=
while [ $# -gt 0 ]; do
    case "$1" in
        -h | --help)
            usage
            exit 0
            ;;
        --commit)
            [ $# -ge 2 ] || die_usage "--commit needs a revision"
            rev=$2
            rev_given=1
            shift 2
            ;;
        --commit=*)
            rev=${1#--commit=}
            rev_given=1
            shift
            ;;
        -*)
            die_usage "unknown option: $1"
            ;;
        *)
            [ -z "$tag" ] || die_usage "one tag only (got '$tag' and '$1')"
            tag=$1
            shift
            ;;
    esac
done
[ -n "$tag" ] || die_usage "no tag given"
[ "$rev_given" -eq 0 ] || [ -n "$rev" ] || die_usage "--commit needs a revision"
if ! printf '%s\n' "$tag" | grep -Eq '^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$'; then
    die_usage "'$tag' is not vMAJOR.MINOR.PATCH (for example v0.0.7)"
fi
want=${tag#v}

top=$(git rev-parse --show-toplevel 2>/dev/null) || {
    echo "preflight: not inside a git work tree" >&2
    exit 1
}
cd "$top" || exit 1

if ! git fetch --quiet origin '+refs/heads/main:refs/remotes/origin/main'; then
    echo "preflight: REFUSED: could not fetch main from origin, so nothing can be checked" >&2
    exit 1
fi
main=$(git rev-parse --verify --quiet 'refs/remotes/origin/main^{commit}') || {
    echo "preflight: REFUSED: origin/main does not resolve after the fetch" >&2
    exit 1
}
[ -n "$rev" ] || rev=origin/main
commit=$(git rev-parse --verify --quiet "$rev^{commit}") || {
    echo "preflight: REFUSED: '$rev' is not a commit" >&2
    exit 1
}

reasons=0
refuse() {
    reasons=$((reasons + 1))
    echo "preflight: REFUSED: $1" >&2
}

# 1. The version the build will stamp on the jar must be the tag's.
if have=$(git show "$commit:$build_file" 2>/dev/null | bash "$parser"); then
    [ "$have" = "$want" ] || refuse "$build_file at ${commit} says version $have, the tag says $want (bump it in a pull request first)"
else
    refuse "could not read the version from $build_file at ${commit}"
fi

# 2. The tag must be new, here and on origin.
if git rev-parse --verify --quiet "refs/tags/$tag" >/dev/null; then
    refuse "tag $tag already exists locally (on $(git rev-parse "refs/tags/$tag^{commit}"))"
fi
if remote_tags=$(git ls-remote --tags origin "refs/tags/$tag"); then
    [ -z "$remote_tags" ] || refuse "tag $tag already exists on origin; a published tag is never moved, tag the next patch"
else
    refuse "could not list the tags on origin (git ls-remote failed)"
fi

# 3. The commit must be origin/main's tip: on main, and nothing merged after it.
if ! git merge-base --is-ancestor "$commit" "$main"; then
    refuse "commit ${commit} is not reachable from origin/main (${main})"
elif [ "$commit" != "$main" ]; then
    refuse "origin/main (${main}) has moved past commit ${commit}: $(git rev-list --count "$commit..$main") commit(s) later"
fi

# 4. Tagging the checked-out commit with uncommitted changes means the tag is not what the tree shows.
if [ "$rev_given" -eq 1 ] && head=$(git rev-parse --verify --quiet 'HEAD^{commit}') && [ "$head" = "$commit" ]; then
    if [ -n "$(git status --porcelain --untracked-files=no)" ]; then
        refuse "--commit is the checked-out HEAD and tracked files have uncommitted changes (git status)"
    fi
fi

if [ "$reasons" -gt 0 ]; then
    echo "preflight: $reasons reason(s); no tag was created" >&2
    exit 1
fi

echo "preflight: ok: $tag on ${commit} (origin/main), $build_file says $want"
echo "Create and push the tag with:"
echo "  git tag -a $tag ${commit} -m \"$tag\""
echo "  git push origin $tag"

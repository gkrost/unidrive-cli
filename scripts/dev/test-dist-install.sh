#!/usr/bin/env bash
# test-dist-install.sh: regression tests of dist/install.sh's startup-cache training block. Exit 0 when every case passes.
#   bash scripts/dev/test-dist-install.sh
#
# gkrost/unidrive-cli#1401: the training run is best effort, and under `set -e` that must hold for every step of it —
# not only the training command. An unusable temp directory (full, unwritable, nonexistent) used to abort the install
# right after the jar and launcher were replaced and before the systemd units; the whole block now runs in a guarded
# subshell that prints one warning and lets the install continue, with the scratch dir removed on every exit path.
#
# The fixture runs the installer against a fake HOME with a stub JAR, a stub systemctl (the real user session is never
# touched) and UNIDRIVE_JAVA pointed at a stub java, so the 120 s-capped training run finishes in milliseconds.
set -u

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0
ok() { pass=$((pass + 1)); echo "ok   $1"; }
bad() { fail=$((fail + 1)); echo "FAIL $1: $2"; }

printf 'not a jar, but install.sh only copies it\n' > "$tmp/fake.jar"

# Stub java: the launcher execs UNIDRIVE_JAVA; `-version` answers like a JDK 25 so the installer's runtime check
# passes. The full training invocation is logged, and UNIDRIVE_TEST_JAVA_EXIT=1 makes the training run fail.
cat > "$tmp/java-stub" <<'EOF'
#!/usr/bin/env bash
[[ -n "${UNIDRIVE_TEST_JAVA_LOG:-}" ]] && printf '%s\n' "$*" >> "${UNIDRIVE_TEST_JAVA_LOG}"
if [[ "${1:-}" == "-version" ]]; then
    echo 'openjdk version "25"' >&2
    exit 0
fi
exit "${UNIDRIVE_TEST_JAVA_EXIT:-0}"
EOF
chmod +x "$tmp/java-stub"

# Stub systemctl: logs every call so the installer's unit stop/start/daemon-reload never reach a real session.
cat > "$tmp/systemctl" <<'EOF'
#!/usr/bin/env bash
printf 'systemctl %s\n' "$*" >> "${SYSTEMCTL_LOG:?}"
exit 0
EOF
chmod +x "$tmp/systemctl"

mkdir -p "$tmp/path-stubs"
ln -sf "$tmp/systemctl" "$tmp/path-stubs/systemctl"

units_installed() { # <home>
    local unit
    for unit in universal-drive.service universal-drive@.service universal-drive-mount@.service; do
        [[ -f "$1/.config/systemd/user/$unit" ]] || return 1
    done
    for unit in unidrive.service unidrive@.service unidrive-mount@.service; do
        [[ -L "$1/.local/share/systemd/user/$unit" ]] || return 1
    done
}

# run_install <case-dir> <tmpdir> — one installer run; <tmpdir> is what the training block's mktemp sees, and the
# caller decides whether it exists (unusable-temp cases pass a missing or read-only one). The installer's CWD is
# isolated per case, so a broken guard that keeps running past a failed mktemp litters there where the tests see it.
run_install() {
    local case_dir="$1" tmpdir="$2"
    mkdir -p "${case_dir}/case-home" "${case_dir}/cwd"
    (
        cd "${case_dir}/cwd" &&
            HOME="${case_dir}/case-home" \
                TMPDIR="${tmpdir}" \
                UNIDRIVE_JAVA="${tmp}/java-stub" \
                UNIDRIVE_TEST_JAVA_LOG="${case_dir}/training.log" \
                SYSTEMCTL_LOG="${case_dir}/systemctl.log" \
                PATH="${tmp}/path-stubs:${PATH}" \
                bash "${repo}/dist/install.sh" "${tmp}/fake.jar" >"${case_dir}/install.out" 2>&1
    )
}

# --- unusable_tmpdir_install_still_completes_the_remaining_steps: a nonexistent TMPDIR kills mktemp, and the
# installer must still copy the systemd units and the log dir and exit 0 (gkrost/unidrive-cli#1401).
case1="${tmp}/case-nonexistent-tmpdir"
if run_install "$case1" "${case1}/never-created"; then status=0; else status=$?; fi
if [[ ${status} -eq 0 ]] && units_installed "${case1}/case-home" \
    && [[ -d "${case1}/case-home/.local/share/unidrive" ]]; then
    ok "unusable_tmpdir_install_still_completes_the_remaining_steps"
else
    bad "unusable_tmpdir_install_still_completes_the_remaining_steps" \
        "exit=${status} $(tail -3 "${case1}/install.out" 2>/dev/null | tr '\n' ' ')"
fi

# --- unusable_tmpdir_prints_a_warning_and_leaves_nothing_behind: a read-only TMPDIR must surface the training
# warning, and neither the unusable directory nor the installer's CWD may receive training leftovers
# (gkrost/unidrive-cli#1401).
case2="${tmp}/case-readonly-tmpdir"
mkdir -p "${case2}/ro-tmpdir"
chmod 500 "${case2}/ro-tmpdir"
if run_install "$case2" "${case2}/ro-tmpdir"; then status=0; else status=$?; fi
warnings=$(grep -cF 'startup-cache training failed' "${case2}/install.out" 2>/dev/null || true)
ro_entries=$(find "${case2}/ro-tmpdir" -mindepth 1 2>/dev/null | wc -l)
litter=$(find "${case2}/cwd" -mindepth 1 2>/dev/null | wc -l)
if [[ ${status} -eq 0 && "${warnings}" -ge 1 && "${ro_entries}" -eq 0 && "${litter}" -eq 0 ]] \
    && units_installed "${case2}/case-home"; then
    ok "unusable_tmpdir_prints_a_warning_and_leaves_nothing_behind"
else
    bad "unusable_tmpdir_prints_a_warning_and_leaves_nothing_behind" \
        "exit=${status} warnings=${warnings} ro_entries=${ro_entries} litter=${litter} $(tail -3 "${case2}/install.out" 2>/dev/null | tr '\n' ' ')"
fi

# --- failing_training_run_does_not_abort_the_install: the launcher stub exits 1 during the training run; the
# install still completes and the scratch dir is removed (best-effort training, gkrost/unidrive-cli#1392).
case3="${tmp}/case-failing-training"
mkdir -p "${case3}/scratch"
if UNIDRIVE_TEST_JAVA_EXIT=1 run_install "$case3" "${case3}/scratch"; then status=0; else status=$?; fi
trained=$(grep -cF 'sync --dry-run' "${case3}/training.log" 2>/dev/null || true)
scratch_entries=$(find "${case3}/scratch" -mindepth 1 2>/dev/null | wc -l)
if [[ ${status} -eq 0 && "${trained}" -ge 1 && "${scratch_entries}" -eq 0 ]] \
    && units_installed "${case3}/case-home"; then
    ok "failing_training_run_does_not_abort_the_install"
else
    bad "failing_training_run_does_not_abort_the_install" \
        "exit=${status} trained=${trained} scratch=${scratch_entries} $(tail -3 "${case3}/install.out" 2>/dev/null | tr '\n' ' ')"
fi

# --- happy_path_trains_the_cache_and_removes_the_scratch_dir: a successful training run reaches the launcher
# with the training profile and leaves no scratch dir behind (gkrost/unidrive-cli#1392).
case4="${tmp}/case-happy-path"
mkdir -p "${case4}/scratch"
if run_install "$case4" "${case4}/scratch"; then status=0; else status=$?; fi
trained=$(grep -cF 'sync --dry-run' "${case4}/training.log" 2>/dev/null || true)
scratch_entries=$(find "${case4}/scratch" -mindepth 1 2>/dev/null | wc -l)
if [[ ${status} -eq 0 && "${trained}" -ge 1 && "${scratch_entries}" -eq 0 ]] \
    && units_installed "${case4}/case-home"; then
    ok "happy_path_trains_the_cache_and_removes_the_scratch_dir"
else
    bad "happy_path_trains_the_cache_and_removes_the_scratch_dir" \
        "exit=${status} trained=${trained} scratch=${scratch_entries} $(tail -3 "${case4}/install.out" 2>/dev/null | tr '\n' ' ')"
fi

echo "$pass passed, $fail failed"
[[ ${fail} -eq 0 ]]

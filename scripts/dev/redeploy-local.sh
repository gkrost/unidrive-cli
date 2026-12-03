#!/usr/bin/env bash
#
# redeploy-local.sh — rebuild + redeploy unidrive (JVM CLI) and the
# unidrive-mount-linux Rust co-daemon to the local ~/.local install.
#
# Deploys whatever branch each repo is CURRENTLY checked out on — be on the
# branch you want deployed (normally main) before running.
#
# Safe under a running daemon/mount: a running JVM holds its jar open, so we
# unlink the old jar and copy a fresh inode rather than overwriting in place.
# Overwriting in place (what the gradle `:app:cli:deploy` task does) can
# corrupt a running JVM's lazy class-loading — see AGENTS.md "never hot-swap
# a .jar on a running JVM". A running daemon keeps the OLD code until you
# restart it.
#
# Warns up front when a unidrive FUSE mount or a daemon is running: restarting the daemon under a
# live mount tears its IPC socket and in-flight FUSE operations fail with EIO. The script itself never
# restarts the daemon or unmounts anything.
#
# Usage: redeploy-local.sh [--check-running]
#   --check-running   only report a live mount / daemon (exit 0), build and deploy nothing
#
# Env:
#   UNIDRIVE_MOUNT_REPO   path to the unidrive-mount-linux repo
#                         (default: <this repo>/../unidrive-mount-linux)
#
set -euo pipefail

check_only=0

case "${1:-}" in
  -h | --help)
    sed -n '2,26p' "$0"
    exit 0
    ;;
  "") ;;
  --check-running) check_only=1 ;;
  *)
    printf 'unknown argument: %s (try --help)\n' "$1" >&2
    exit 2
    ;;
esac

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MOUNT_REPO="${UNIDRIVE_MOUNT_REPO:-$(cd "${REPO_ROOT}/.." && pwd)/unidrive-mount-linux}"
LIB_DIR="${HOME}/.local/lib/unidrive"
# Build logs live under the user's cache dir, not a fixed /tmp path a
# pre-planted symlink on a shared host could redirect.
LOG_DIR="${XDG_CACHE_HOME:-${HOME}/.cache}/unidrive"

log() { printf '[redeploy] %s\n' "$*"; }
die() {
  printf '[redeploy] ERROR: %s\n' "$*" >&2
  exit 1
}

# Active unidrive FUSE mounts (source "unidrive") and running daemons / co-daemons.
warn_if_running() {
  local mounts daemons codaemons
  mounts="$(findmnt -rn -t fuse,fuse.unidrive -S unidrive -o TARGET 2>/dev/null || true)"
  daemons="$(pgrep -f 'unidrive[^ ]*\.jar.* (daemon run|autostart)' 2>/dev/null || true)"
  codaemons="$(pgrep -x unidrive-mount 2>/dev/null || true)"
  if [[ -n "${mounts}" ]]; then
    log "WARNING: active unidrive FUSE mount(s): $(tr '\n' ' ' <<<"${mounts}")"
  fi
  if [[ -n "${daemons}" || -n "${codaemons}" ]]; then
    log "WARNING: unidrive daemon/co-daemon running (pids: $(tr '\n' ' ' <<<"${daemons} ${codaemons}"))"
  fi
  if [[ -n "${mounts}" || -n "${daemons}" || -n "${codaemons}" ]]; then
    log "WARNING: restarting the daemon under a live mount fails in-flight FUSE operations with EIO;"
    log "WARNING: finish or stop work on the mount first. This script does not restart anything itself."
  fi
}

warn_if_running
if [[ "${check_only}" -eq 1 ]]; then
  exit 0
fi

mkdir -p "${LOG_DIR}"

# --- unidrive JVM CLI ---
ud_branch="$(git -C "${REPO_ROOT}" rev-parse --abbrev-ref HEAD)"
ud_commit="$(git -C "${REPO_ROOT}" rev-parse --short HEAD)"
log "unidrive: building :app:cli:shadowJar from '${ud_branch}' (${ud_commit})"
if ! (cd "${REPO_ROOT}/core" && ./gradlew :app:cli:shadowJar --console=plain) >"${LOG_DIR}/redeploy-ud.log" 2>&1; then
  tail -25 "${LOG_DIR}/redeploy-ud.log" >&2
  die "unidrive build failed (full log: ${LOG_DIR}/redeploy-ud.log)"
fi

shopt -s nullglob
jars=("${REPO_ROOT}"/core/app/cli/build/libs/unidrive-*.jar)
shopt -u nullglob
[[ ${#jars[@]} -gt 0 ]] || die "no shadowJar found under core/app/cli/build/libs"
# Version sort, not text sort: 0.0.10 must sort after 0.0.9 (same as install.sh).
jar="$(printf '%s\n' "${jars[@]}" | sort -V | tail -1)"

mkdir -p "${LIB_DIR}"
target="${LIB_DIR}/$(basename "${jar}")"
if pgrep -f "${target}" >/dev/null 2>&1; then
  log "note: a JVM is running ${target##*/}; it keeps the OLD code until restarted (safe: unlink-then-copy)."
fi
rm -f "${target}"
cp "${jar}" "${target}"
log "unidrive: deployed ${target} ($(stat -c%s "${target}") bytes)"
# The startup caches beside the jar are keyed to the jar that built them. After a jar replacement a stale
# unidrive.jsa is rejected on every start and never regenerated (AutoCreateSharedArchive does not rebuild a
# rejected archive), so every deploy that swaps the jar deletes them here, as dist/install.sh does; the next
# start recreates whichever cache the launcher picks.
rm -f "${LIB_DIR}/unidrive.jsa" "${LIB_DIR}/unidrive.aot"
# DaemonAutospawn reads the launchers' static JVM flags from jvm-flags.txt beside the jar; without it a
# spawned daemon starts with only the heap cap.
cp "${REPO_ROOT}/dist/launcher/jvm-flags.txt" "${LIB_DIR}/jvm-flags.txt"
log "unidrive: deployed ${LIB_DIR}/jvm-flags.txt"

# The launcher names the jar by file name, and the file name carries the version: after a version bump the old
# launcher keeps starting the previous jar. Render it from the same template and flag list as dist/install.sh.
debug_agent=""
for candidate in "${REPO_ROOT}"/core/app/cli/build/libs/kotlinx-coroutines-debug-*.jar; do
  if [[ -f "${candidate}" ]]; then
    cp "${candidate}" "${LIB_DIR}/"
    debug_agent="${LIB_DIR}/$(basename "${candidate}")"
  fi
done
static_flags=""
while IFS= read -r flag; do
  flag="${flag%%#*}"
  flag="${flag//[[:space:]]/}"
  if [[ -n "${flag}" ]]; then
    static_flags+="\"${flag}\" "
  fi
done <"${REPO_ROOT}/dist/launcher/jvm-flags.txt"
bin_dir="${HOME}/.local/bin"
mkdir -p "${bin_dir}"
launcher_tmp="$(mktemp "${bin_dir}/.unidrive.XXXXXX")"
sed -e "s|@STATIC_FLAGS_SH@|${static_flags% }|" -e "s|@JAR@|${target}|" -e "s|@COROUTINES_DEBUG_AGENT@|${debug_agent}|" \
  "${REPO_ROOT}/dist/launcher/unidrive.sh.tmpl" >"${launcher_tmp}"
chmod +x "${launcher_tmp}"
mv -f "${launcher_tmp}" "${bin_dir}/unidrive"
log "unidrive: launcher ${bin_dir}/unidrive now starts $(basename "${target}")"

# --- unidrive-mount-linux Rust co-daemon ---
if [[ -e "${MOUNT_REPO}/.git" ]]; then # -e not -d: a git worktree's .git is a file, not a dir
  m_branch="$(git -C "${MOUNT_REPO}" rev-parse --abbrev-ref HEAD)"
  m_commit="$(git -C "${MOUNT_REPO}" rev-parse --short HEAD)"
  log "unidrive-mount: cargo build --release from '${m_branch}' (${m_commit})"
  if ! (cd "${MOUNT_REPO}" && cargo build --release) >"${LOG_DIR}/redeploy-mount.log" 2>&1; then
    tail -25 "${LOG_DIR}/redeploy-mount.log" >&2
    die "unidrive-mount build failed (full log: ${LOG_DIR}/redeploy-mount.log)"
  fi
  mbin="${MOUNT_REPO}/target/release/unidrive-mount"
  [[ -f "${mbin}" ]] || die "no unidrive-mount binary at ${mbin}"
  rm -f "${LIB_DIR}/unidrive-mount"
  cp "${mbin}" "${LIB_DIR}/unidrive-mount"
  log "unidrive-mount: deployed ${LIB_DIR}/unidrive-mount ($(stat -c%s "${LIB_DIR}/unidrive-mount") bytes)"
else
  log "unidrive-mount: repo not found at ${MOUNT_REPO} (set UNIDRIVE_MOUNT_REPO); skipped."
fi

log "done — deployed: $("${HOME}/.local/bin/unidrive" --version 2>/dev/null | head -1)"
log "restart any running daemon/mount to pick up the new code."

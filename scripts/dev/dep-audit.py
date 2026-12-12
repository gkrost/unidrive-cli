#!/usr/bin/env python3
"""Dependency audit: what is behind, what is stale, what has moved.

Reads the version catalog, the `force()` pins, plugin versions, the Gradle wrapper, the pinned GitHub Actions and the
JDK versions of this repo, and (optionally) a Cargo repo and the resolved transitive set, and prints a Markdown report:

  * updates     newer stable release, graded major / minor / patch
  * stale       no release for a year (a project that may be abandoned)
  * successors  coordinates that moved or alternatives worth a look, from dep-audit-successors.toml

Dependabot already opens the update PRs; this report covers what it cannot see: a renamed group id (detekt ->
dev.detekt), staleness, the JDK and Rust toolchains, Cargo.lock, and successor projects. Standard library only.

  python3 scripts/dev/dep-audit.py [--cargo DIR] [--transitive] [--out FILE]

GITHUB_TOKEN (or `gh auth login`) lifts GitHub's anonymous rate limit; without it the Actions check may be partial.
"""
import argparse
import concurrent.futures as cf
import datetime as dt
import json
import os
import re
import shutil
import subprocess
import sys
import time
import tomllib
import urllib.request
from pathlib import Path

UA = "unidrive-dep-audit (+https://github.com/gkrost/universal-drive-core)"
CENTRAL = "https://repo.maven.apache.org/maven2/"
PORTAL = "https://plugins.gradle.org/m2/"
STALE_DAYS = 365
LEVEL_ORDER = {"major": 0, "minor": 1, "release": 2, "patch": 3}

PRE_RE = re.compile(r"(?i)(?:^|[-._])(alpha|beta|rc|cr|milestone|m|snapshot|preview|dev|eap|ea)(?=[-._\d]|$)")
PRE_RANK = {"alpha": 1, "beta": 2, "milestone": 3, "m": 3, "rc": 4, "cr": 4}

PLUGIN_REF_RE = re.compile(r'id\("([^"]+)"\)\s+version\s+libs\.versions\.([\w.\-]+?)\.get\(\)')
KOTLIN_REF_RE = re.compile(r'kotlin\("([\w.\-]+)"\)\s+version\s+libs\.versions\.([\w.\-]+?)\.get\(\)')
PLUGIN_LIT_RE = re.compile(r'id\("([^"]+)"\)\s+version\s+"([^"]+)"')
FORCE_RE = re.compile(r'force\("([^":]+):([^":]+):([^"]+)"\)')
ACTION_RE = re.compile(r"uses:\s*([\w.\-]+/[\w.\-]+)((?:/[\w.\-/]+)?)@[0-9a-f]{40}\s*#\s*(v?\d[\w.\-]*)")
JAVA_RES = (
    re.compile(r"java-version:\s*['\"]?(\d+)"),
    re.compile(r"jvmToolchain\((\d+)\)"),
    re.compile(r"JavaLanguageVersion\.of\((\d+)\)"),
)
NOT_ARTIFACTS = {"plexus", "project", "ow2", "maven-shared-components", "common-parent"}


# ---------------------------------------------------------------- versions

def is_pre(v):
    return PRE_RE.search(v) is not None


def vkey(v):
    """Sort key: numeric base, then stable above any pre-release, then pre-release rank (alpha < beta < m < rc)."""
    m = PRE_RE.search(v)
    head = v[: m.start()] if m else v
    base = tuple(int(x) for x in re.findall(r"\d+", head))
    if not m:
        return (base, 1, 0, ())
    tail = tuple(int(x) for x in re.findall(r"\d+", v[m.end():]))
    return (base, 0, PRE_RANK.get(m.group(1).lower(), 0), tail)


def newest_after(cur, versions):
    """The newest version above `cur`. A pre-release is only offered while `cur` is itself a pre-release."""
    ck = vkey(cur)
    cand = [v for v in versions if (is_pre(cur) or not is_pre(v)) and vkey(v) > ck]
    # Of one version's flavours (-jre, -android) the one this dependency uses wins.
    return max(cand, key=lambda v: (vkey(v), flavour(v) == flavour(cur))) if cand else None


def flavour(v):
    """What is left of a version without its digits: `-jre`, `-android`, or the dots of a plain one."""
    return re.sub(r"\d+", "", v)


def level(cur, latest):
    bc, bl = vkey(cur)[0], vkey(latest)[0]
    if bc[:1] != bl[:1]:
        return "major"
    if bc[1:2] != bl[1:2]:
        return "minor"
    if bc == bl and is_pre(cur) and not is_pre(latest):
        return "release"
    return "patch"


# ---------------------------------------------------------------- network

def http_get(url, headers=None, timeout=20):
    req = urllib.request.Request(url, headers={"User-Agent": UA, **(headers or {})})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read().decode()


def maven_meta(g, a):
    """(versions, date of the last release) from Central, else the Gradle Plugin Portal."""
    err = None
    for base in (CENTRAL, PORTAL):
        try:
            d = http_get(f"{base}{g.replace('.', '/')}/{a}/maven-metadata.xml")
        except Exception as e:  # not on this repository, or unreachable
            err = e
            continue
        versions = re.findall(r"<version>([^<]+)</version>", d)
        lu = re.search(r"<lastUpdated>(\d{8})", d)
        if versions:
            return versions, (dt.datetime.strptime(lu.group(1), "%Y%m%d").date() if lu else None)
    raise RuntimeError(f"{g}:{a}: {err}")


_gh_headers = None


def gh_headers():
    global _gh_headers
    if _gh_headers is None:
        token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
        if not token and shutil.which("gh"):
            r = subprocess.run(["gh", "auth", "token"], capture_output=True, text=True)
            token = r.stdout.strip() if r.returncode == 0 else None
        _gh_headers = {"Authorization": f"Bearer {token}"} if token else {}
        _gh_headers["Accept"] = "application/vnd.github+json"
    return _gh_headers


def gh_latest_tag(repo):
    api = f"https://api.github.com/repos/{repo}"
    try:
        tag = json.loads(http_get(f"{api}/releases/latest", gh_headers()))["tag_name"]
        if re.match(r"v?\d", tag):
            return tag
    except Exception:
        pass
    tags = []
    for page in (1, 2, 3):  # a repo whose latest release is not a version tag (codeql-action ships bundles)
        d = json.loads(http_get(f"{api}/tags?per_page=100&page={page}", gh_headers()))
        tags += [t["name"] for t in d if re.fullmatch(r"v?\d+(\.\d+){1,2}", t["name"])]
        if len(d) < 100:
            break
    return max(tags, key=vkey) if tags else None


# ---------------------------------------------------------------- Gradle side

def _norm(s):
    return re.sub(r"[^a-z0-9]", "", s.lower())


def catalog_deps(catalog_text, kts_texts):
    """Direct dependencies: catalog libraries and plugins, plugins declared in build scripts, `force()` pins."""
    cat = tomllib.loads(catalog_text)
    versions = cat.get("versions", {})
    by_norm = {_norm(k): v for k, v in versions.items()}

    def resolve(spec):
        v = spec.get("version")
        if isinstance(v, str):
            return v, None
        if isinstance(v, dict) and "ref" in v:
            return versions.get(v["ref"]), v["ref"]
        return None, None

    deps = []
    for name, spec in cat.get("libraries", {}).items():
        module = spec.get("module") or f"{spec.get('group')}:{spec.get('name')}"
        cur, ref = resolve(spec)
        if cur:
            g, a = module.split(":")
            deps.append(dict(g=g, a=a, cur=cur, ref=ref, where="libs.versions.toml"))
    for name, spec in cat.get("plugins", {}).items():
        cur, ref = resolve(spec)
        if cur:
            deps.append(dict(g=spec["id"], a=spec["id"] + ".gradle.plugin", cur=cur, ref=ref, where="libs.versions.toml"))
    for where, text in kts_texts.items():
        for pid, key in PLUGIN_REF_RE.findall(text):
            if _norm(key) in by_norm:
                deps.append(dict(g=pid, a=pid + ".gradle.plugin", cur=by_norm[_norm(key)], ref=key, where=where))
        for pid, key in KOTLIN_REF_RE.findall(text):
            if _norm(key) in by_norm:
                pid = "org.jetbrains.kotlin." + pid
                deps.append(dict(g=pid, a=pid + ".gradle.plugin", cur=by_norm[_norm(key)], ref=key, where=where))
        for pid, cur in PLUGIN_LIT_RE.findall(text):
            deps.append(dict(g=pid, a=pid + ".gradle.plugin", cur=cur, ref=None, where=where))
        for g, a, cur in FORCE_RE.findall(text):
            deps.append(dict(g=g, a=a, cur=cur, ref=None, where=where + " (force)"))
    seen, out = set(), []
    for d in deps:  # one row per coordinate; the catalog entry wins over a repeated declaration
        if (d["g"], d["a"]) not in seen:
            seen.add((d["g"], d["a"]))
            out.append(d)
    return out


def check_maven(deps):
    """Fill in `latest`, `level`, `last` per dependency. Returns (rows, errors)."""
    errors = []

    def one(d):
        try:
            versions, last = maven_meta(d["g"], d["a"])
        except Exception as e:
            return d, None, None, str(e)
        return d, newest_after(d["cur"], versions), last, None

    rows = []
    with cf.ThreadPoolExecutor(8) as ex:
        for d, latest, last, err in ex.map(one, deps):
            if err:
                errors.append(err)
                continue
            rows.append({**d, "latest": latest, "level": level(d["cur"], latest) if latest else None, "last": last})
    return rows, errors


def transitive_rows(metadata_text, direct_ga):
    comps = re.findall(r'<component group="([^"]+)" name="([^"]+)" version="([^"]+)"', metadata_text)
    cur = {}
    for g, a, v in comps:
        if a.endswith(("-parent", "_parent", "-bom")) or a in NOT_ARTIFACTS or (g, a) in direct_ga:
            continue
        if (g, a) not in cur or vkey(v) > vkey(cur[(g, a)]):
            cur[(g, a)] = v
    deps = [dict(g=g, a=a, cur=v, ref=None, where="resolved") for (g, a), v in sorted(cur.items())]
    rows, errors = check_maven(deps)
    return [r for r in rows if r["latest"]], len(deps), errors


def check_wrapper(text, errors):
    m = re.search(r"gradle-([\d.]+)-bin\.zip", text)
    try:
        latest = json.loads(http_get("https://services.gradle.org/versions/current"))["version"]
    except (OSError, ValueError, KeyError) as e:
        errors.append(f"Gradle wrapper: latest unknown ({e})")
        latest = None
    return m.group(1), latest


def check_actions(texts):
    found = {}
    for text in texts:
        for repo, _sub, tag in ACTION_RE.findall(text):
            if repo not in found or vkey(tag) > vkey(found[repo]):
                found[repo] = tag
    rows, errors = [], []

    def one(item):
        repo, cur = item
        try:
            return repo, cur, gh_latest_tag(repo), None
        except Exception as e:
            return repo, cur, None, f"{repo}: {e}"

    with cf.ThreadPoolExecutor(4) as ex:
        for repo, cur, latest, err in ex.map(one, sorted(found.items())):
            if err or not latest:
                errors.append(err or f"{repo}: no version tag found")
            elif vkey(latest) > vkey(cur):
                rows.append(dict(name=repo, cur=cur, latest=latest, level=level(cur, latest)))
    return rows, errors


def java_versions(texts, errors):
    used = set()
    for text in texts:
        for rx in JAVA_RES:
            used.update(int(x) for x in rx.findall(text))
    try:
        d = json.loads(http_get("https://api.adoptium.net/v3/info/available_releases"))
        return sorted(used), d["most_recent_lts"], d["most_recent_feature_release"]
    except (OSError, ValueError, KeyError) as e:
        errors.append(f"JDK: latest unknown ({e})")
        return sorted(used), None, None


# ---------------------------------------------------------------- Cargo side

def cargo_direct(toml_text):
    t = tomllib.loads(toml_text)
    names = set()
    for section in ("dependencies", "dev-dependencies", "build-dependencies"):
        for name, spec in t.get(section, {}).items():
            names.add(spec.get("package", name) if isinstance(spec, dict) else name)
    return names


def cargo_locked(lock_text):
    locked = {}
    for p in tomllib.loads(lock_text).get("package", []):
        if p["name"] not in locked or vkey(p["version"]) > vkey(locked[p["name"]]):
            locked[p["name"]] = p["version"]
    return locked


def check_cargo(root):
    root = Path(root)
    direct = set()
    for f in root.rglob("Cargo.toml"):
        if "target" not in f.relative_to(root).parts:
            direct |= cargo_direct(f.read_text())
    locked = cargo_locked((root / "Cargo.lock").read_text())
    own = {p["name"] for p in tomllib.loads((root / "Cargo.lock").read_text()).get("package", []) if "source" not in p}
    rows, errors, info = [], [], {}
    for name in sorted(direct - own):
        if name not in locked:
            continue
        time.sleep(1)  # crates.io asks for at most one request per second
        try:
            c = json.loads(http_get(f"https://crates.io/api/v1/crates/{name}"))["crate"]
        except Exception as e:
            errors.append(f"crate {name}: {e}")
            continue
        latest = c.get("max_stable_version") or c["max_version"]
        last = dt.datetime.fromisoformat(c["updated_at"].replace("Z", "+00:00")).date()
        info[name] = dict(latest=latest, last=last)
        if vkey(latest) > vkey(locked[name]):
            rows.append(dict(name=name, cur=locked[name], latest=latest, level=level(locked[name], latest), last=last))
    toolchain = None
    if shutil.which("rustc"):
        local = subprocess.run(["rustc", "--version"], capture_output=True, text=True).stdout.split()[1]
        stable = tomllib.loads(http_get("https://static.rust-lang.org/dist/channel-rust-stable.toml"))["pkg"]["rust"]["version"].split()[0]
        toolchain = (local, stable)
    return rows, errors, info, len(locked) - len(own) - len(direct & set(locked)), toolchain


# ---------------------------------------------------------------- successors

def match_successors(rules, maven_coords, crates):
    hits = []
    for r in rules:
        m = r["match"]
        if r["kind"] == "maven":
            found = [f"{g}:{a}" for g, a in maven_coords
                     if (f"{g}:{a}" == m if ":" in m else (g == m or g.startswith(m + ".")))]
        else:
            found = [c for c in crates if c == m]
        if found:
            hits.append((r, found))
    return hits


def successor_status(rule):
    to = rule.get("to")
    if not to:
        return None
    try:
        if rule["kind"] == "maven":
            versions, last = maven_meta(*to.split(":"))
            stable = [v for v in versions if not is_pre(v)]
            return f"{max(stable, key=vkey)} (released {last})" if stable else f"{max(versions, key=vkey)} (pre-release only, {last})"
        c = json.loads(http_get(f"https://crates.io/api/v1/crates/{to}"))["crate"]
        return f"{c.get('max_stable_version') or c['max_version']} (updated {c['updated_at'][:10]})"
    except Exception as e:
        return f"lookup failed: {e}"


# ---------------------------------------------------------------- report

def _group(rows):
    """One line per (version setting, current, latest): the six ktor artifacts are one row."""
    groups = {}
    for r in rows:
        key = (r.get("ref") or f"{r['g']}:{r['a']}", r["cur"], r["latest"])
        groups.setdefault(key, []).append(r)
    out = []
    for (label, cur, latest), rs in groups.items():
        name = f"{rs[0]['g']}:{rs[0]['a']}" if len(rs) == 1 else f"{label} ({len(rs)} artifacts)"
        out.append(dict(name=name, cur=cur, latest=latest, level=rs[0]["level"], where=rs[0]["where"]))
    return out


def table(rows, cols):
    if not rows:
        return ["_none_", ""]
    lines = ["| " + " | ".join(h for h, _ in cols) + " |", "|" + "---|" * len(cols)]
    for r in rows:
        lines.append("| " + " | ".join(str(r.get(k, "")) for _, k in cols) + " |")
    return lines + [""]


def render(data, today):
    out = [f"# Dependency audit, {today}", ""]
    upd = sorted(_group([r for r in data["maven"] if r["latest"]]) + data["actions"] + data.get("crates", []),
                 key=lambda r: (LEVEL_ORDER[r["level"]], r["name"]))
    stale = [dict(name=f"{r['g']}:{r['a']}", last=r["last"], days=(today - r["last"]).days)
             for r in data["maven"] if r.get("last") and (today - r["last"]).days > STALE_DAYS]
    stale += [dict(name=f"crate {n}", last=i["last"], days=(today - i["last"]).days)
              for n, i in data.get("crate_info", {}).items() if (today - i["last"]).days > STALE_DAYS]
    mature = {f for rule, found, _ in data["successors"] if rule["level"] == "mature" for f in found}
    quiet = [r for r in stale if r["name"] in mature or r["name"].removeprefix("crate ") in mature]
    stale = [r for r in stale if r not in quiet]  # a finished project is not an abandoned one: rules mark it "mature"
    out += ["## Summary", ""]
    counts = {k: sum(1 for r in upd if r["level"] == k) for k in LEVEL_ORDER}
    out += [f"- direct updates: {counts['major']} major, {counts['minor']} minor, {counts['release']} to a final release, {counts['patch']} patch",
            f"- stale (no release in {STALE_DAYS} days): {len(stale)}" + (f", plus {len(quiet)} marked mature" if quiet else ""),
            f"- successor / alternative notes: {len(data['successors'])}", ""]

    out += ["## Updates (direct dependencies, pins, plugins, Actions)", ""]
    out += table(upd, [("Dependency", "name"), ("Current", "cur"), ("Latest", "latest"), ("Level", "level"), ("Where", "where")])

    wr = data["wrapper"]
    out += ["## Toolchain", "",
            f"- Gradle wrapper {wr[0]}" + (" (latest unknown)" if wr[1] is None
                                            else f" -> **{wr[1]}**" if vkey(wr[1]) > vkey(wr[0]) else " (current)"),
            f"- JDK in use: {', '.join(map(str, data['java'][0]))}; " + ("latest unknown" if data["java"][1] is None
            else f"latest LTS {data['java'][1]}, latest feature release {data['java'][2]}")]
    if data.get("rust"):
        local, stable = data["rust"]
        out.append(f"- rustc {local}" + (f" -> **{stable}** stable" if vkey(stable) > vkey(local) else " (current)"))
    if data.get("cargo_transitive") is not None:
        out.append(f"- Cargo.lock holds {data['cargo_transitive']} transitive crates; `cargo update` takes their patch and minor bumps")
    out.append("")

    out += ["## Stale", ""]
    out += table(sorted(stale, key=lambda r: -r["days"]), [("Dependency", "name"), ("Last release", "last"), ("Days ago", "days")])

    out += ["## Successors and alternatives", ""]
    if data["successors"]:
        for rule, found, status in data["successors"]:
            tag = {"moved": "**moved**", "mature": "mature (not stale)"}.get(rule["level"], "watch")
            to = f" -> `{rule['to']}`" + (f", now {status}" if status else "") if rule.get("to") else ""
            out.append(f"- {tag}: `{', '.join(found)}`{to}. {rule['note']}")
    else:
        out.append("_none_")
    out.append("")

    if data.get("transitive") is not None:
        rows, total, limit = data["transitive"], data["transitive_total"], 150
        counts = {k: sum(1 for r in rows if r["level"] == k) for k in LEVEL_ORDER}
        out += ["## Resolved transitives (build tooling included)", "",
                f"{total} artifacts in verification-metadata.xml outside the direct set: {counts['major']} major, "
                f"{counts['minor']} minor, {counts['patch']} patch behind. Mostly detekt, Maven resolver and CycloneDX classpath; "
                "raise a floor with a `force()` pin only for a CVE.", "",
                "<details><summary>Details</summary>", ""]
        groups = {}
        for r in rows:  # io.ktor's thirty artifacts on one version are one line
            groups.setdefault((r["g"], r["cur"], r["latest"], r["level"]), []).append(r)
        lines = [dict(name=f"{g} ({len(rs)} artifacts)" if len(rs) > 1 else f"{g}:{rs[0]['a']}", cur=c, latest=l, level=lv)
                 for (g, c, l, lv), rs in groups.items()]
        lines.sort(key=lambda r: (LEVEL_ORDER[r["level"]], r["name"]))
        shown = lines[:limit]
        out += table(shown, [("Artifact", "name"), ("Current", "cur"), ("Latest", "latest"), ("Level", "level")])
        if len(lines) > limit:
            out += [f"_{len(lines) - limit} more not shown_", ""]
        out += ["</details>", ""]

    if data["errors"]:
        out += ["## Lookups that failed", ""] + [f"- {e}" for e in data["errors"]] + [""]
    return "\n".join(out)


# ---------------------------------------------------------------- main

def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--root", default=Path(__file__).resolve().parents[2], type=Path, help="repository root")
    ap.add_argument("--cargo", type=Path, help="also audit a Cargo repository (Cargo.lock at its root)")
    ap.add_argument("--transitive", action="store_true", help="also check the resolved set in verification-metadata.xml")
    ap.add_argument("--out", type=Path, help="write the report here instead of stdout")
    args = ap.parse_args(argv)
    root = args.root
    core = root / "core"

    kts = {str(f.relative_to(root)): f.read_text() for f in list(core.rglob("*.gradle.kts")) + [root / "settings.gradle.kts"]
           if "build" not in f.relative_to(root).parts[:-1] and f.exists()}
    workflows = [f.read_text() for f in sorted((root / ".github").rglob("*.yml"))]
    deps = catalog_deps((core / "gradle/libs.versions.toml").read_text(), kts)

    print(f"checking {len(deps)} Gradle coordinates ...", file=sys.stderr)
    maven, errors = check_maven(deps)
    data = dict(maven=maven, errors=errors)  # every row: the stale list needs the current ones too
    actions, e = check_actions(workflows)
    data["actions"] = [dict(r, where=".github") for r in actions]
    errors += e
    data["wrapper"] = check_wrapper((core / "gradle/wrapper/gradle-wrapper.properties").read_text(), errors)
    data["java"] = java_versions(workflows + list(kts.values()), errors)

    if args.transitive:
        print("checking the resolved set ...", file=sys.stderr)
        rows, total, e = transitive_rows((core / "gradle/verification-metadata.xml").read_text(), {(d["g"], d["a"]) for d in deps})
        data.update(transitive=rows, transitive_total=total)
        errors += e

    crates = set()
    if args.cargo:
        print("checking Cargo ...", file=sys.stderr)
        rows, e, info, trans, rust = check_cargo(args.cargo)
        data.update(crates=[dict(r, where="Cargo.toml") for r in rows], crate_info=info, cargo_transitive=trans, rust=rust)
        errors += e
        crates = set(info)

    rules = tomllib.loads((Path(__file__).with_name("dep-audit-successors.toml")).read_text()).get("successor", [])
    data["successors"] = [(r, found, successor_status(r)) for r, found in match_successors(rules, {(d["g"], d["a"]) for d in deps}, crates)]

    report = render(data, dt.date.today())
    if args.out:
        args.out.write_text(report)
    else:
        print(report)


if __name__ == "__main__":
    main()

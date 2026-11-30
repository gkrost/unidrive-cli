import datetime as dt
import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location("dep_audit", Path(__file__).with_name("dep-audit.py"))
audit = importlib.util.module_from_spec(spec)
spec.loader.exec_module(audit)

CATALOG = """
[versions]
kotlin = "2.4.21"
ktor = "3.6.1"
shadow = "9.6.1"
[libraries]
ktor-client-core = { module = "io.ktor:ktor-client-core", version.ref = "ktor" }
ktor-client-mock = { module = "io.ktor:ktor-client-mock", version.ref = "ktor" }
picocli = { module = "info.picocli:picocli", version = "4.7.7" }
[plugins]
kotlin-serialization = { id = "org.jetbrains.kotlin.plugin.serialization", version.ref = "kotlin" }
"""
KTS = {
    "core/build.gradle.kts": 'kotlin("jvm") version libs.versions.kotlin.get() apply false\n'
                             'configurations.all { resolutionStrategy { force("com.google.guava:guava:33.8.0-jre") } }',
    "core/app/cli/build.gradle.kts": 'id("com.gradleup.shadow") version libs.versions.shadow.get()',
    "core/settings.gradle.kts": 'id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"',
}


class VersionOrderTest(unittest.TestCase):
    def test_a_release_candidate_is_not_offered_to_a_stable_dependency(self):
        self.assertIsNone(audit.newest_after("2.4.21", ["2.4.21", "2.5.0-RC2"]))

    def test_a_pre_release_is_offered_a_later_pre_release_and_the_final_release(self):
        self.assertEqual("4.0.0-rc-7", audit.newest_after("4.0.0-rc-5", ["4.0.0-alpha-13", "4.0.0-rc-7"]))
        self.assertEqual("4.0.0", audit.newest_after("4.0.0-rc-7", ["4.0.0-rc-7", "4.0.0"]))

    def test_guava_flavour_suffix_is_not_a_pre_release(self):
        self.assertEqual("33.9.0-jre", audit.newest_after("33.8.0-jre", ["33.8.0-jre", "33.9.0-jre"]))

    def test_of_one_version_s_flavours_the_dependency_s_own_flavour_wins(self):
        versions = ["33.8.0-jre", "33.9.0-android", "33.9.0-jre"]
        self.assertEqual("33.9.0-jre", audit.newest_after("33.8.0-jre", versions))
        self.assertEqual("33.9.0-android", audit.newest_after("33.8.0-android", ["33.9.0-jre", "33.9.0-android"]))

    def test_levels(self):
        self.assertEqual("major", audit.level("1.9.9", "2.0.0"))
        self.assertEqual("minor", audit.level("2.0.5", "2.1.0"))
        self.assertEqual("patch", audit.level("3.6.1", "3.6.2"))
        self.assertEqual("release", audit.level("4.0.0-rc-7", "4.0.0"))


class ParsingTest(unittest.TestCase):
    def setUp(self):
        self.deps = {(d["g"], d["a"]): d for d in audit.catalog_deps(CATALOG, KTS)}

    def test_catalog_libraries_keep_their_version_setting(self):
        self.assertEqual("ktor", self.deps[("io.ktor", "ktor-client-core")]["ref"])
        self.assertEqual("4.7.7", self.deps[("info.picocli", "picocli")]["cur"])

    def test_plugins_force_pins_and_settings_plugins_are_found(self):
        self.assertEqual("9.6.1", self.deps[("com.gradleup.shadow", "com.gradleup.shadow.gradle.plugin")]["cur"])
        self.assertEqual("2.4.21", self.deps[("org.jetbrains.kotlin.jvm", "org.jetbrains.kotlin.jvm.gradle.plugin")]["cur"])
        self.assertEqual("33.8.0-jre", self.deps[("com.google.guava", "guava")]["cur"])
        self.assertEqual("1.0.0", self.deps[("org.gradle.toolchains.foojay-resolver-convention",
                                              "org.gradle.toolchains.foojay-resolver-convention.gradle.plugin")]["cur"])

    def test_actions_keep_the_newest_pinned_tag_per_repository(self):
        text = ("uses: actions/checkout@" + "a" * 40 + " # v7.0.1\n"
                "uses: github/codeql-action/init@" + "b" * 40 + " # v4.39.3\n"
                "uses: ./.github/actions/pinned-git\n")
        found = {}
        for repo, _sub, tag in audit.ACTION_RE.findall(text):
            found[repo] = tag
        self.assertEqual({"actions/checkout": "v7.0.1", "github/codeql-action": "v4.39.3"}, found)

    def test_cargo_dev_dependencies_and_renamed_packages_count_as_direct(self):
        names = audit.cargo_direct('[dependencies]\nfuse3 = "0.10"\n[dev-dependencies]\nalias = { package = "tempfile", version = "3" }')
        self.assertEqual({"fuse3", "tempfile"}, names)


class SuccessorTest(unittest.TestCase):
    RULES = [
        dict(kind="maven", match="io.gitlab.arturbosch.detekt", level="moved", note="n"),
        dict(kind="maven", match="info.picocli:picocli", level="watch", note="n"),
        dict(kind="crate", match="fuse3", level="watch", note="n"),
    ]

    def test_a_group_rule_matches_the_group_and_its_subgroups_but_not_a_lookalike(self):
        coords = {("io.gitlab.arturbosch.detekt", "detekt-cli"), ("io.gitlab.arturbosch.detektx", "other")}
        (rule, found), = audit.match_successors(self.RULES[:1], coords, set())
        self.assertEqual(["io.gitlab.arturbosch.detekt:detekt-cli"], found)

    def test_a_coordinate_rule_matches_only_that_artifact(self):
        self.assertEqual([], audit.match_successors(self.RULES[1:2], {("info.picocli", "picocli-codegen")}, set()))

    def test_crate_rules_need_the_crate_to_be_a_dependency(self):
        self.assertEqual([], audit.match_successors(self.RULES[2:], set(), set()))
        self.assertEqual(1, len(audit.match_successors(self.RULES[2:], set(), {"fuse3"})))


class RenderTest(unittest.TestCase):
    def test_the_report_names_updates_stale_dependencies_and_moves(self):
        today = dt.date(2026, 11, 29)
        data = dict(
            maven=[dict(g="io.ktor", a="ktor-client-core", cur="3.6.1", latest="3.6.2", level="patch", ref="ktor",
                        where="libs.versions.toml", last=dt.date(2026, 11, 20)),
                   dict(g="io.socket", a="socket.io-client", cur="2.1.2", latest="2.1.3", level="patch", ref=None,
                        where="libs.versions.toml", last=dt.date(2025, 2, 18))],
            actions=[], errors=["x: timed out"], wrapper=("9.9.2", "9.9.3"), java=([25, 27], 25, 27),
            successors=[(dict(level="moved", to="dev.detekt:detekt-cli", note="Moved."), ["io.gitlab.arturbosch.detekt:detekt-cli"], "2.0.0-alpha.6")])
        report = audit.render(data, today)
        self.assertIn("io.socket:socket.io-client", report.split("## Stale")[1].split("##")[0])
        self.assertIn("**moved**", report)
        self.assertIn("9.9.3", report)
        self.assertIn("x: timed out", report)

    def _data(self, maven, wrapper=("9.9.2", "9.9.3"), java=([25, 27], 25, 27)):
        return dict(maven=maven, actions=[], errors=[], wrapper=wrapper, java=java, successors=[])

    def test_a_current_dependency_with_no_release_for_a_year_is_stale_and_not_an_update(self):
        today = dt.date(2026, 11, 29)
        row = dict(g="io.socket", a="socket.io-client", cur="2.1.2", latest=None, level=None, ref=None,
                   where="libs.versions.toml", last=today - dt.timedelta(days=400))
        report = audit.render(self._data([row]), today)
        self.assertIn("io.socket:socket.io-client", report.split("## Stale")[1].split("##")[0])
        self.assertNotIn("socket.io-client", report.split("## Updates")[1].split("## Toolchain")[0])

    def test_a_mature_dependency_is_left_out_of_stale_and_still_named(self):
        today = dt.date(2026, 11, 29)
        old = today - dt.timedelta(days=500)
        rows = [dict(g="info.picocli", a="picocli", cur="4.7.7", latest=None, level=None, ref=None, where="x", last=old),
                dict(g="io.socket", a="socket.io-client", cur="2.1.2", latest=None, level=None, ref=None, where="x", last=old)]
        data = self._data(rows)
        data["successors"] = [(dict(level="mature", note="Finished."), ["info.picocli:picocli"], None)]
        report = audit.render(data, today)
        stale = report.split("## Stale")[1].split("##")[0]
        self.assertNotIn("picocli", stale)
        self.assertIn("io.socket:socket.io-client", stale)
        self.assertIn("mature (not stale)", report)
        self.assertIn("plus 1 marked mature", report)

    def test_an_unknown_latest_wrapper_and_jdk_say_so_instead_of_current(self):
        report = audit.render(self._data([], wrapper=("9.9.2", None), java=([25], None, None)), dt.date(2026, 11, 29))
        toolchain = report.split("## Toolchain")[1].split("##")[0]
        self.assertIn("latest unknown", toolchain)
        self.assertNotIn("(current)", toolchain)


class GuardTest(unittest.TestCase):
    def test_an_outage_of_the_wrapper_or_jdk_lookup_is_an_error_not_a_crash(self):
        def down(*_a, **_k):
            raise OSError("unreachable")
        real, audit.http_get = audit.http_get, down
        try:
            errors = []
            self.assertEqual(("9.9.2", None), audit.check_wrapper("distributionUrl=gradle-9.9.2-bin.zip", errors))
            self.assertEqual(([25], None, None), audit.java_versions(["JavaLanguageVersion.of(25)"], errors))
            self.assertEqual(2, len(errors))
        finally:
            audit.http_get = real


if __name__ == "__main__":
    unittest.main()

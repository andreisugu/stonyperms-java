#!/usr/bin/env python3
"""Unit tests for scripts/check-upstream.py (stonyperms-java)."""

from __future__ import annotations

import importlib.util
import io
import json
import sys
import unittest
import zipfile
from pathlib import Path
from unittest import mock

SCRIPT_PATH = Path(__file__).resolve().parent / "check-upstream.py"
SPEC = importlib.util.spec_from_file_location("check_upstream_java", SCRIPT_PATH)
assert SPEC and SPEC.loader
MOD = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = MOD
SPEC.loader.exec_module(MOD)


def make_quilt_jar(fabricloader_ver: str) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        qmj = {
            "schema_version": 1,
            "quilt_loader": {
                "id": "quilt_loader",
                "provides": [{"id": "fabricloader", "version": fabricloader_ver}],
            },
        }
        zf.writestr("quilt.mod.json", json.dumps(qmj))
    return buf.getvalue()


class JavaUpstreamWatchTests(unittest.TestCase):
    def test_prerelease_and_mc_classification(self) -> None:
        self.assertFalse(MOD.is_prerelease("26.4.1"))
        self.assertFalse(MOD.is_prerelease("0.170.1+26.4.1"))
        self.assertFalse(MOD.is_prerelease("26.3.build.278-stable"))
        self.assertTrue(MOD.is_prerelease("26.4.1.build.90-beta"))
        self.assertTrue(MOD.is_prerelease("26.4.1.5-beta"))
        self.assertTrue(MOD.is_prerelease("4.4.2-SNAPSHOT"))
        self.assertTrue(MOD.is_prerelease("0.31.0-beta.9"))
        self.assertTrue(MOD.is_prerelease("25w14a"))

        self.assertTrue(MOD.is_stable_mc_version("26.4.1"))
        self.assertTrue(MOD.is_stable_mc_version("26.5"))
        self.assertFalse(MOD.is_stable_mc_version("26.4-rc-1"))
        self.assertFalse(MOD.is_stable_mc_version("26.4-snapshot-10"))

    def test_minecraft_release_detection(self) -> None:
        f, latest = MOD.evaluate_minecraft("26.4.1", {"latest": {"release": "26.4.1", "snapshot": "26.5-snapshot-1"}})
        self.assertIsNone(f)
        self.assertEqual(latest, "26.4.1")

        f2, latest2 = MOD.evaluate_minecraft("26.4.1", {"latest": {"release": "26.5", "snapshot": "26.5"}})
        self.assertEqual(latest2, "26.5")
        assert f2 is not None
        self.assertEqual(f2.dedup_key, "minecraft:26.5")
        self.assertEqual(f2.labels, ("upstream-release", "upstream:minecraft"))

    def test_velocity_ignores_snapshot_and_triggers_stable(self) -> None:
        builds = {"4.4.1": [{"id": 1, "channel": "STABLE"}], "4.5.0": [{"id": 3, "channel": "STABLE"}]}
        f_none, v_none = MOD.evaluate_velocity("4.4.1", ["4.4.2-SNAPSHOT", "4.4.1"], lambda v: builds[v])
        self.assertIsNone(f_none)
        self.assertEqual(v_none, "4.4.1")

        f_new, v_new = MOD.evaluate_velocity("4.4.1", ["4.5.1-SNAPSHOT", "4.5.0", "4.4.1"], lambda v: builds[v])
        self.assertEqual(v_new, "4.5.0")
        assert f_new is not None
        self.assertEqual(f_new.dedup_key, "velocity:4.5.0")
        self.assertEqual(f_new.labels, ("upstream-release", "upstream:velocity"))

    def test_paper_ignores_beta_bumps_and_triggers_graduation_and_newer_mc(self) -> None:
        # Beta-only 26.4.1 -> zero alerts even if build advances from 90 to 150
        fs_beta, _ = MOD.evaluate_paper(
            "26.4.1",
            "26.4.1.build.90-beta",
            ["26.5-rc-1", "26.4.1", "26.3"],
            lambda mc: [{"id": 150, "channel": "BETA"}] if mc == "26.4.1" else [{"id": 278, "channel": "STABLE"}],
            maven_paper_versions=["26.4.1.build.150-beta"],
        )
        self.assertEqual(fs_beta, [])

        # 26.4.1 graduates to STABLE + 26.5 STABLE appears -> two distinct findings
        def builds(mc: str) -> list[dict[str, object]]:
            if mc == "26.4.1":
                return [{"id": 160, "channel": "STABLE"}]
            if mc == "26.5":
                return [{"id": 12, "channel": "STABLE"}]
            return []

        fs_grad, _ = MOD.evaluate_paper(
            "26.4.1",
            "26.4.1.build.90-beta",
            ["26.5", "26.4.1", "26.3"],
            builds,
            maven_paper_versions=["26.4.1.build.160-stable", "26.5.build.12-stable"],
        )
        self.assertEqual([f.dedup_key for f in fs_grad], ["paper:stable-26.4.1", "paper:stable-26.5"])
        self.assertIn("26.4.1.build.160-stable", fs_grad[0].title)

    def test_folia_waits_for_stable_on_or_above_pinned_mc(self) -> None:
        f_old, _ = MOD.evaluate_folia("26.4.1", ["26.3", "26.2"], lambda _: [{"id": 31, "channel": "STABLE"}])
        self.assertIsNone(f_old)

        f_alpha, _ = MOD.evaluate_folia(
            "26.4.1",
            ["26.4.1", "26.3"],
            lambda mc: [{"id": 5, "channel": "ALPHA"}] if mc == "26.4.1" else [{"id": 31, "channel": "STABLE"}],
        )
        self.assertIsNone(f_alpha)

        f_stable, _ = MOD.evaluate_folia(
            "26.4.1",
            ["26.4.1", "26.3"],
            lambda mc: [{"id": 10, "channel": "STABLE"}] if mc == "26.4.1" else [],
        )
        assert f_stable is not None
        self.assertEqual(f_stable.dedup_key, "folia:stable-26.4.1")
        self.assertEqual(f_stable.labels, ("upstream-release", "upstream:folia"))

    def test_fabric_loader_and_api_ignore_prereleases(self) -> None:
        meta = [{"version": "0.21.0-beta.1", "stable": False}, {"version": "0.20.1", "stable": True}]
        f_none, _ = MOD.evaluate_fabric_loader("0.20.1", meta)
        self.assertIsNone(f_none)

        meta2 = [{"version": "0.21.0", "stable": True}, {"version": "0.20.1", "stable": False}]
        f_new, _ = MOD.evaluate_fabric_loader("0.20.1", meta2)
        assert f_new is not None
        self.assertEqual(f_new.dedup_key, "fabric-loader:0.21.0")

        modrinth_beta_only = [
            {"id": "1", "version_number": "0.171.0+26.4.1", "version_type": "beta", "game_versions": ["26.4.1"]},
            {"id": "2", "version_number": "0.170.1+26.4.1", "version_type": "release", "game_versions": ["26.4.1"]},
        ]
        fs_none, _ = MOD.evaluate_fabric_api("26.4.1", "0.170.1+26.4.1", modrinth_beta_only)
        self.assertEqual(fs_none, [])

        modrinth_rel = [
            {"id": "3", "version_number": "0.171.0+26.4.1", "version_type": "release", "game_versions": ["26.4.1"]},
        ]
        fs_rel, _ = MOD.evaluate_fabric_api("26.4.1", "0.170.1+26.4.1", modrinth_rel)
        self.assertEqual([f.dedup_key for f in fs_rel], ["fabric-api:0.171.0+26.4.1"])

    def test_quilt_parses_jar_and_ignores_betas(self) -> None:
        jar = make_quilt_jar("0.20.1")
        self.assertEqual(MOD.parse_quilt_provides_fabricloader(jar), "0.20.1")

        # Today: 0.31.0-beta.9 ignored, 0.30.2 == verified, 26.4.1 in meta but provides 0.19.5 < 0.20.0 -> 0 findings
        fs_today, _ = MOD.evaluate_quilt(
            "26.4.1",
            "0.20.1",
            "0.30.2",
            [{"version": "0.31.0-beta.9"}, {"version": "0.30.2"}],
            [{"version": "26.4.1", "stable": True}, {"version": "26.3", "stable": True}],
            lambda _: "0.19.5",
        )
        self.assertEqual(fs_today, [])

        # Tomorrow: 0.31.0 full release providing fabricloader 0.20.1 + 26.4.1 in game meta
        fs_new, _ = MOD.evaluate_quilt(
            "26.4.1",
            "0.20.1",
            "0.30.2",
            [{"version": "0.31.0"}, {"version": "0.30.2"}],
            [{"version": "26.4.1", "stable": True}],
            lambda _: "0.20.1",
        )
        self.assertEqual([f.dedup_key for f in fs_new], ["quilt-loader:0.31.0", "quilt-game:26.4.1"])
        self.assertIn("satisfies Fabric Loader `>=0.20.0`", fs_new[0].body)

    def test_neoforge_ignores_betas_and_detects_graduation_and_newer_mc(self) -> None:
        fs_beta, _ = MOD.evaluate_neoforge(
            "26.4.1",
            "26.4.1.5-beta",
            ["26.4.0.34-beta", "26.4.1.5-beta", "26.4.1.6-beta", "26.5.0.1-beta"],
        )
        self.assertEqual(fs_beta, [])

        fs_grad, _ = MOD.evaluate_neoforge(
            "26.4.1",
            "26.4.1.5-beta",
            ["26.4.1.5-beta", "26.4.1.10", "26.5.0.2"],
        )
        self.assertEqual([f.dedup_key for f in fs_grad], ["neoforge:stable-26.4.1", "neoforge:stable-26.5"])

    def test_maven_bridge_api_helper(self) -> None:
        f_none, _ = MOD.evaluate_maven_full_release(
            "placeholderapi", "PlaceholderAPI", "paper/build.gradle.kts", "2.12.3",
            ["2.12.3", "2.13.0-beta.1", "2.13.0-SNAPSHOT"], "upstream:placeholderapi", "./gradlew :paper:test",
        )
        self.assertIsNone(f_none)

        f_new, _ = MOD.evaluate_maven_full_release(
            "fabric-permissions-api", "fabric-permissions-api", "fabric/build.gradle.kts", "0.7.2",
            ["0.7.2", "0.8.0-rc.1", "0.8.0"], "upstream:fabric-permissions-api", "./gradlew :fabric:test",
        )
        assert f_new is not None
        self.assertEqual(f_new.dedup_key, "fabric-permissions-api:0.8.0")
        self.assertEqual(f_new.labels, ("upstream-release", "upstream:fabric-permissions-api"))

    def test_issue_exists_uses_marker_search(self) -> None:
        finding = MOD.Finding("paper:stable-26.4.1", "T", "B", ("upstream-release", "upstream:paper"))
        with mock.patch.object(MOD, "github_request", return_value=(200, {"total_count": 1})) as m_req:
            self.assertTrue(MOD.issue_exists("owner/repo", "tok", finding))
            self.assertIn("/search/issues", m_req.call_args[0][1])


if __name__ == "__main__":
    unittest.main()

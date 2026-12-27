#!/usr/bin/env python3
"""Watch Minecraft and Java platform upstreams for StonyPerms Java.

Run daily by .github/workflows/upstream-watch.yml. Checks upstream **full
releases** against Gradle build pins and opens **one separate, labeled GitHub
issue per platform/component** whenever a new full release appears:

  * Minecraft (Mojang version_manifest_v2 `latest.release`)
  * Velocity (PaperMC Fill v3 `STABLE`/`DEFAULT` channel, non-SNAPSHOT)
  * Paper (PaperMC Fill v3 `STABLE`/`DEFAULT` — beta->stable graduation on our
    MC line OR first STABLE build on a newer stable MC line)
  * Folia (PaperMC Fill v3 `STABLE`/`DEFAULT` on our MC line or newer)
  * Fabric Loader (`meta.fabricmc.net` `stable == true`)
  * Fabric API (Modrinth `version_type == "release"` on our MC line or newer)
  * Quilt Loader (`meta.quiltmc.org` non-prerelease loader + `quilt.mod.json`
    `provides.fabricloader` inspection + Quilt Meta stable game versions)
  * NeoForge (NeoForged Maven non-prerelease — beta->stable graduation on our
    MC line OR first full release on a newer stable MC line)
  * fabric-permissions-api (`me.lucko:fabric-permissions-api` Maven Central)
  * PlaceholderAPI (`me.clip:placeholderapi` HelpChat Maven)

Prereleases (alpha, beta, rc, pre, snapshot, dev, nightly, canary) are strictly
ignored. Every issue embeds an immutable dedup marker
(`<!-- stonyperms-upstream-watch: <key> -->`) searched via GitHub Search API
(with repo-issues fallback) so issues never duplicate even if titles are edited
or >100 historical issues exist.

Usage:
  python3 scripts/check-upstream.py [--dry-run]
"""

from __future__ import annotations

import argparse
import io
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Any

API_BASE = "https://api.github.com"
REPO_ROOT = Path(__file__).resolve().parent.parent
UA = "stonyperms-java-upstream-watch/2.0"

MARKER_PREFIX = "stonyperms-upstream-watch:"
STABLE_FILL_CHANNELS = {"STABLE", "DEFAULT"}

# Live-verified Quilt Loader baseline (verified on Quilt Loader 0.30.2 + MC 26.3;
# 0.30.2 provides fabricloader 0.19.5 while Fabric API on 26.4.1 requires >=0.20.0).
VERIFIED_QUILT_LOADER = "0.30.2"

PRERELEASE_RE = re.compile(
    r"(?:^|[._-])(alpha|beta|rc|pre|dev|snapshot|nightly|canary)(?:$|[._\d-])",
    re.IGNORECASE,
)
STABLE_MC_RE = re.compile(r"^\d+\.\d+(?:\.\d+)?$")

LABEL_DEFS: dict[str, tuple[str, str]] = {
    "upstream-release": ("0e8a16", "Upstream full release available"),
    "upstream:minecraft": ("006b75", "Mojang Minecraft full release"),
    "upstream:velocity": ("1d76db", "Velocity proxy full release"),
    "upstream:paper": ("0075ca", "Paper server/API full release"),
    "upstream:folia": ("2ea44f", "Folia server full release"),
    "upstream:fabric": ("d4c5f9", "Fabric Loader or Fabric API full release"),
    "upstream:quilt": ("9b59b6", "Quilt Loader full release / MC support"),
    "upstream:neoforge": ("d93f0b", "NeoForge full release"),
    "upstream:fabric-permissions-api": ("5319e7", "fabric-permissions-api full release"),
    "upstream:placeholderapi": ("fbca04", "PlaceholderAPI full release"),
}


@dataclass(frozen=True)
class Finding:
    dedup_key: str
    title: str
    body: str
    labels: tuple[str, ...]


def is_prerelease(ver: str) -> bool:
    """Return True if a version denotes a prerelease (ignores +build metadata)."""
    core = ver.strip().split("+", 1)[0]
    if not core:
        return True
    if core.lower() in {"nightly", "canary", "latest", "edge"}:
        return True
    if re.search(r"\d{2}w\d{2}[a-z]", core, re.IGNORECASE):
        return True
    return bool(PRERELEASE_RE.search(core))


def is_stable_mc_version(ver: str) -> bool:
    """Return True only for Mojang full release versions like 26.4.1 or 26.5."""
    return bool(STABLE_MC_RE.fullmatch(ver.strip()))


def semver_key(ver: str) -> tuple[int, ...]:
    """Extract numeric version tuple from the core version (before -pre / +build)."""
    core = ver.strip().lstrip("vV").split("+", 1)[0].split("-", 1)[0]
    return tuple(int(p) for p in re.findall(r"\d+", core))


def mc_tuple3(mc_ver: str) -> tuple[int, int, int]:
    """Normalize a stable Minecraft version to (major, minor, patch)."""
    parts = semver_key(mc_ver)
    if len(parts) == 2:
        return (parts[0], parts[1], 0)
    if len(parts) >= 3:
        return (parts[0], parts[1], parts[2])
    return (0, 0, 0)


def marker_comment(dedup_key: str) -> str:
    return f"<!-- {MARKER_PREFIX} {dedup_key} -->"


def fetch_bytes(url: str, retries: int = 3) -> bytes:
    last_err: Exception | None = None
    for attempt in range(retries):
        req = urllib.request.Request(url, headers={"User-Agent": UA})
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                return resp.read()
        except urllib.error.HTTPError as err:
            if err.code in {429, 500, 502, 503, 504} and attempt + 1 < retries:
                time.sleep(1.5 * (attempt + 1))
                last_err = err
                continue
            raise
        except (urllib.error.URLError, TimeoutError) as err:
            last_err = err
            if attempt + 1 < retries:
                time.sleep(1.5 * (attempt + 1))
                continue
            raise
    raise RuntimeError(f"GET {url} failed after retries: {last_err}")


def fetch_text(url: str) -> str:
    return fetch_bytes(url).decode("utf-8", errors="replace")


def fetch_json(url: str) -> Any:
    return json.loads(fetch_text(url))


def maven_versions(url: str) -> list[str]:
    root = ET.fromstring(fetch_text(url))
    return [el.text.strip() for el in root.findall("./versioning/versions/version") if el.text]


def github_request(
    method: str,
    url: str,
    token: str | None = None,
    payload: dict[str, Any] | None = None,
    retries: int = 3,
) -> tuple[int, Any]:
    headers = {
        "Accept": "application/vnd.github+json",
        "User-Agent": UA,
        "X-GitHub-Api-Version": "2022-11-28",
    }
    if token:
        headers["Authorization"] = f"Bearer {token}"
    body = None
    if payload is not None:
        body = json.dumps(payload).encode("utf-8")
        headers["Content-Type"] = "application/json"

    last_err: Exception | None = None
    for attempt in range(retries):
        req = urllib.request.Request(url, data=body, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                raw = resp.read()
                return resp.status, (json.loads(raw.decode("utf-8")) if raw else None)
        except urllib.error.HTTPError as err:
            if err.code == 404:
                return 404, None
            detail = err.read().decode("utf-8", errors="replace")
            if err.code in {429, 500, 502, 503, 504} and attempt + 1 < retries:
                time.sleep(1.5 * (attempt + 1))
                last_err = err
                continue
            raise RuntimeError(f"GitHub API {method} {url} failed ({err.code}): {detail}") from err
        except (urllib.error.URLError, TimeoutError) as err:
            last_err = err
            if attempt + 1 < retries:
                time.sleep(1.5 * (attempt + 1))
                continue
            raise RuntimeError(f"GitHub API {method} {url} network error: {err}") from err
    raise RuntimeError(f"GitHub API {method} {url} failed after retries: {last_err}")


def extract_gradle_val(rel_path: str, var_name: str, repo_root: Path | None = None) -> str:
    root = repo_root or REPO_ROOT
    text = (root / rel_path).read_text(encoding="utf-8")
    m = re.search(rf'val\s+{re.escape(var_name)}\s*=\s*"([^"]+)"', text)
    if not m:
        raise RuntimeError(f"Could not find val {var_name} in {rel_path}")
    return m.group(1)


def extract_gradle_dep_version(rel_path: str, group_artifact: str, repo_root: Path | None = None) -> str:
    root = repo_root or REPO_ROOT
    text = (root / rel_path).read_text(encoding="utf-8")
    m = re.search(rf'"{re.escape(group_artifact)}:([^"$]+)"', text)
    if not m:
        raise RuntimeError(f"Could not find {group_artifact}:<version> in {rel_path}")
    return m.group(1)


def parse_quilt_provides_fabricloader(jar_bytes: bytes) -> str | None:
    """Read quilt.mod.json from a quilt-loader jar and return the provided fabricloader version."""
    with zipfile.ZipFile(io.BytesIO(jar_bytes)) as zf:
        qmj = json.loads(zf.read("quilt.mod.json").decode("utf-8"))
    for item in qmj.get("quilt_loader", {}).get("provides", []):
        if isinstance(item, dict) and item.get("id") == "fabricloader":
            ver = str(item.get("version", "")).strip()
            return ver or None
    return None


def latest_stable_fill_build(builds: list[dict[str, Any]]) -> dict[str, Any] | None:
    """Return the highest-id STABLE/DEFAULT build from a PaperMC Fill v3 builds payload."""
    stable = [b for b in builds if str(b.get("channel", "")).upper() in STABLE_FILL_CHANNELS]
    if not stable:
        return None
    return max(stable, key=lambda b: int(b.get("id", 0)))


# --- Pure evaluation functions (unit-tested directly) ---


def evaluate_minecraft(pinned_mc: str, manifest: dict[str, Any]) -> tuple[Finding | None, str]:
    latest_mc = str(manifest.get("latest", {}).get("release", "")).strip()
    if not latest_mc or not is_stable_mc_version(latest_mc):
        return None, latest_mc or "(none)"
    if mc_tuple3(latest_mc) <= mc_tuple3(pinned_mc):
        return None, latest_mc

    dedup_key = f"minecraft:{latest_mc}"
    title = f"Upstream Minecraft full release available: {latest_mc}"
    body = (
        f"Mojang published full release **Minecraft `{latest_mc}`** (currently pinned to `{pinned_mc}`).\n\n"
        f"- **Pinned in `fabric/build.gradle.kts` & `neoforge/build.gradle.kts`:** `{pinned_mc}`\n"
        f"- **Latest Mojang release:** `{latest_mc}`\n\n"
        f"### Update checklist\n"
        f"1. Wait for matching full releases on Paper, Folia, Fabric API, Quilt Loader, NeoForge, Velocity, Gate, and Pumpkin (each watched separately).\n"
        f"2. Update Gradle pins across `paper/`, `fabric/`, `neoforge/`, and `velocity/` once ready.\n"
        f"3. Run `./gradlew build --no-daemon` and live smoke checks.\n"
        f"4. Regenerate storefronts (`./scripts/generate-storefronts.sh`), sync `web/` from `stonyperms-gate`, and run `./scripts/check-family-parity.sh`.\n\n"
        f"{marker_comment(dedup_key)}\n"
    )
    return Finding(dedup_key, title, body, ("upstream-release", "upstream:minecraft")), latest_mc


def evaluate_velocity(
    pinned_velocity: str,
    fill_versions: list[str],
    get_builds: Any,
) -> tuple[Finding | None, str]:
    stable_candidates = sorted(
        {v for v in fill_versions if not is_prerelease(v) and semver_key(v)},
        key=semver_key,
        reverse=True,
    )
    latest_stable = ""
    latest_build_id: int | None = None
    for ver in stable_candidates[:5]:
        builds = get_builds(ver)
        b = latest_stable_fill_build(builds)
        if b is not None:
            latest_stable = ver
            latest_build_id = int(b.get("id", 0))
            break

    if not latest_stable:
        return None, "(no STABLE release)"

    pinned_is_pre = is_prerelease(pinned_velocity)
    newer = semver_key(latest_stable) > semver_key(pinned_velocity) or (
        pinned_is_pre and semver_key(latest_stable) == semver_key(pinned_velocity)
    )
    if not newer or latest_stable == pinned_velocity:
        return None, latest_stable

    dedup_key = f"velocity:{latest_stable}"
    title = f"Upstream Velocity full release available: {latest_stable}"
    body = (
        f"PaperMC Fill v3 published a newer **STABLE** release of **Velocity**.\n\n"
        f"- **Pinned in `velocity/build.gradle.kts`:** `{pinned_velocity}`\n"
        f"- **Latest STABLE release:** `{latest_stable}` (Fill build `#{latest_build_id}`)\n\n"
        f"### Update checklist\n"
        f"1. Bump `velocityApiVersion` in `velocity/build.gradle.kts` to `{latest_stable}`.\n"
        f"2. Run `./gradlew :velocity:test :velocity:build --no-daemon`.\n"
        f"3. Run `./scripts/live-smoke.sh velocity` and `./scripts/generate-storefronts.sh`.\n\n"
        f"{marker_comment(dedup_key)}\n"
    )
    return Finding(dedup_key, title, body, ("upstream-release", "upstream:velocity")), latest_stable


def evaluate_paper(
    pinned_mc: str,
    pinned_paper: str,
    fill_versions: list[str],
    get_builds: Any,
    maven_paper_versions: list[str] | None = None,
) -> tuple[list[Finding], str]:
    findings: list[Finding] = []
    stable_mc_lines = sorted(
        {v for v in fill_versions if is_stable_mc_version(v)},
        key=mc_tuple3,
        reverse=True,
    )
    pinned_mc_t = mc_tuple3(pinned_mc)
    status_parts: list[str] = []

    def latest_maven_stable(mc: str) -> str:
        if not maven_paper_versions:
            return ""
        matches = [v for v in maven_paper_versions if v.startswith(f"{mc}.") and v.endswith("-stable")]
        return matches[-1] if matches else ""

    # 1. Graduation from prerelease (-alpha/-beta) to STABLE on pinned_mc
    if pinned_mc in stable_mc_lines:
        pinned_builds = get_builds(pinned_mc)
        stable_b = latest_stable_fill_build(pinned_builds)
        if stable_b is not None:
            bid = int(stable_b.get("id", 0))
            status_parts.append(f"{pinned_mc}=STABLE(#{bid})")
            if is_prerelease(pinned_paper):
                maven_ver = latest_maven_stable(pinned_mc) or f"{pinned_mc}.build.{bid}-stable"
                dedup_key = f"paper:stable-{pinned_mc}"
                title = f"Upstream Paper {pinned_mc} graduated to STABLE ({maven_ver})"
                body = (
                    f"**Paper `{pinned_mc}`** has graduated from prerelease to the **STABLE** channel.\n\n"
                    f"- **Pinned in `paper/build.gradle.kts`:** `{pinned_paper}` (prerelease)\n"
                    f"- **Latest STABLE build:** `{maven_ver}` (Fill build `#{bid}`)\n\n"
                    f"### Update checklist\n"
                    f"1. Bump `paperApiVersion` in `paper/build.gradle.kts` to `{maven_ver}`.\n"
                    f"2. Update beta caveats in `docs/limitations.md` and `scripts/generate-storefronts.sh`.\n"
                    f"3. Run `./gradlew :paper:test :paper:build --no-daemon` and `./scripts/live-smoke.sh velocity paper`.\n"
                    f"4. Sync docs/web/storefronts across the family and run `./scripts/check-family-parity.sh`.\n\n"
                    f"{marker_comment(dedup_key)}\n"
                )
                findings.append(Finding(dedup_key, title, body, ("upstream-release", "upstream:paper")))
        else:
            chans = sorted({str(b.get("channel", "")).upper() for b in pinned_builds})
            status_parts.append(f"{pinned_mc}=prerelease({','.join(chans) or 'none'})")

    # 2. First STABLE Paper release on a newer stable MC line (> pinned_mc)
    newer_mc_lines = [mc for mc in stable_mc_lines if mc_tuple3(mc) > pinned_mc_t]
    for mc in newer_mc_lines[:3]:
        builds = get_builds(mc)
        stable_b = latest_stable_fill_build(builds)
        if stable_b is not None:
            bid = int(stable_b.get("id", 0))
            maven_ver = latest_maven_stable(mc) or f"{mc}.build.{bid}-stable"
            status_parts.append(f"newer={mc}:STABLE(#{bid})")
            dedup_key = f"paper:stable-{mc}"
            title = f"Upstream Paper full release available for Minecraft {mc} ({maven_ver})"
            body = (
                f"**Paper** published a **STABLE** release for newer Minecraft line **`{mc}`**.\n\n"
                f"- **Pinned in `paper/build.gradle.kts`:** `{pinned_paper}` (MC `{pinned_mc}`)\n"
                f"- **Latest STABLE on `{mc}`:** `{maven_ver}` (Fill build `#{bid}`)\n\n"
                f"### Update checklist\n"
                f"1. Update `paperApiVersion` in `paper/build.gradle.kts` to `{maven_ver}` (and coordinate MC `{mc}` bump across adapters).\n"
                f"2. Run `./gradlew :paper:test :paper:build --no-daemon` and `./scripts/live-smoke.sh velocity paper`.\n"
                f"3. Regenerate storefronts (`./scripts/generate-storefronts.sh`) and run `./scripts/check-family-parity.sh`.\n\n"
                f"{marker_comment(dedup_key)}\n"
            )
            findings.append(Finding(dedup_key, title, body, ("upstream-release", "upstream:paper")))
            break

    return findings, (", ".join(status_parts) or "no matching MC lines")


def evaluate_folia(
    pinned_mc: str,
    fill_versions: list[str],
    get_builds: Any,
) -> tuple[Finding | None, str]:
    stable_mc_lines = sorted(
        {v for v in fill_versions if is_stable_mc_version(v)},
        key=mc_tuple3,
        reverse=True,
    )
    pinned_mc_t = mc_tuple3(pinned_mc)
    latest_any = stable_mc_lines[0] if stable_mc_lines else "(none)"

    target_lines = [mc for mc in stable_mc_lines if mc_tuple3(mc) >= pinned_mc_t]
    for mc in target_lines[:3]:
        builds = get_builds(mc)
        stable_b = latest_stable_fill_build(builds)
        if stable_b is not None:
            bid = int(stable_b.get("id", 0))
            dedup_key = f"folia:stable-{mc}"
            title = f"Upstream Folia full release available for Minecraft {mc} (build #{bid})"
            body = (
                f"PaperMC Fill v3 published a **STABLE** release of **Folia** for Minecraft **`{mc}`**.\n\n"
                f"- **Target Minecraft line:** `{pinned_mc}`\n"
                f"- **Folia STABLE release:** `{mc}` (Fill build `#{bid}`)\n\n"
                f"### Update checklist\n"
                f"1. Boot and verify `stonyperms-java-paper-*.jar` against Folia `{mc}` build `#{bid}`.\n"
                f"2. Update Folia `26.3` / `{mc}` notes in `docs/limitations.md`, `scripts/generate-storefronts.sh`, and `stonyperms-gate/web/`.\n"
                f"3. Run `./scripts/check-family-parity.sh`.\n\n"
                f"{marker_comment(dedup_key)}\n"
            )
            return Finding(dedup_key, title, body, ("upstream-release", "upstream:folia")), f"{mc}:STABLE(#{bid})"

    return None, f"latest={latest_any} (no STABLE >= {pinned_mc})"


def evaluate_fabric_loader(
    pinned_loader: str,
    meta_loaders: list[dict[str, Any]],
) -> tuple[Finding | None, str]:
    stable_vers = [
        str(entry.get("version", "")).strip()
        for entry in meta_loaders
        if entry.get("stable") is True
        and entry.get("version")
        and not is_prerelease(str(entry["version"]))
    ]
    if not stable_vers:
        return None, "(no stable loader)"
    latest = max(stable_vers, key=semver_key)
    if semver_key(latest) <= semver_key(pinned_loader) or latest == pinned_loader:
        return None, latest

    dedup_key = f"fabric-loader:{latest}"
    title = f"Upstream Fabric Loader full release available: {latest}"
    body = (
        f"Fabric published a newer stable **Fabric Loader** release.\n\n"
        f"- **Pinned in `fabric/build.gradle.kts`:** `{pinned_loader}`\n"
        f"- **Latest stable Fabric Loader:** `{latest}`\n\n"
        f"### Update checklist\n"
        f"1. Bump `loaderVersion` in `fabric/build.gradle.kts` to `{latest}` (keep `fabric.mod.json` `fabricloader` floor conservative for Quilt compatibility unless a newer Loader API is required).\n"
        f"2. Run `./gradlew :fabric:test :fabric:build --no-daemon` and `./scripts/live-smoke.sh velocity fabric`.\n\n"
        f"{marker_comment(dedup_key)}\n"
    )
    return Finding(dedup_key, title, body, ("upstream-release", "upstream:fabric")), latest


def evaluate_fabric_api(
    pinned_mc: str,
    pinned_fapi: str,
    modrinth_versions_on_pinned: list[dict[str, Any]],
    newer_mc: str | None = None,
    modrinth_versions_on_newer: list[dict[str, Any]] | None = None,
) -> tuple[list[Finding], str]:
    findings: list[Finding] = []
    status_parts: list[str] = []

    def best_release(versions: list[dict[str, Any]], target_mc: str) -> dict[str, Any] | None:
        rels = [
            v
            for v in versions
            if str(v.get("version_type", "")).lower() == "release"
            and target_mc in (v.get("game_versions") or [])
            and not is_prerelease(str(v.get("version_number", "")))
            and semver_key(str(v.get("version_number", "")))
        ]
        if not rels:
            return None
        return max(rels, key=lambda v: semver_key(str(v["version_number"])))

    best_pinned = best_release(modrinth_versions_on_pinned, pinned_mc)
    if best_pinned is not None:
        ver = str(best_pinned["version_number"])
        status_parts.append(f"{pinned_mc}={ver}")
        if semver_key(ver) > semver_key(pinned_fapi) and ver != pinned_fapi:
            url = f"https://modrinth.com/mod/fabric-api/version/{best_pinned.get('id', ver)}"
            dedup_key = f"fabric-api:{ver}"
            title = f"Upstream Fabric API full release available: {ver}"
            body = (
                f"A newer full release of **Fabric API** is available for Minecraft `{pinned_mc}`.\n\n"
                f"- **Pinned in `fabric/build.gradle.kts`:** `{pinned_fapi}`\n"
                f"- **Latest full release:** [{ver}]({url})\n\n"
                f"### Update checklist\n"
                f"1. Bump `fabricApiVersion` in `fabric/build.gradle.kts` to `{ver}`.\n"
                f"2. Run `./gradlew :fabric:test :fabric:build --no-daemon` and `./scripts/live-smoke.sh velocity fabric`.\n\n"
                f"{marker_comment(dedup_key)}\n"
            )
            findings.append(Finding(dedup_key, title, body, ("upstream-release", "upstream:fabric")))
    else:
        status_parts.append(f"{pinned_mc}=(none)")

    if newer_mc and modrinth_versions_on_newer:
        best_newer = best_release(modrinth_versions_on_newer, newer_mc)
        if best_newer is not None:
            ver = str(best_newer["version_number"])
            status_parts.append(f"{newer_mc}={ver}")
            url = f"https://modrinth.com/mod/fabric-api/version/{best_newer.get('id', ver)}"
            dedup_key = f"fabric-api:{ver}"
            title = f"Upstream Fabric API full release available for Minecraft {newer_mc}: {ver}"
            body = (
                f"**Fabric API** published a full release for newer Minecraft line **`{newer_mc}`**.\n\n"
                f"- **Pinned in `fabric/build.gradle.kts`:** `{pinned_fapi}` (MC `{pinned_mc}`)\n"
                f"- **Latest full release on `{newer_mc}`:** [{ver}]({url})\n\n"
                f"### Update checklist\n"
                f"1. Coordinate Minecraft `{newer_mc}` update across `fabric/build.gradle.kts`, `fabric.mod.json`, and sibling adapters.\n"
                f"2. Run `./gradlew :fabric:test :fabric:build --no-daemon` and live smoke checks.\n"
                f"3. Regenerate storefronts (`./scripts/generate-storefronts.sh`) and run `./scripts/check-family-parity.sh`.\n\n"
                f"{marker_comment(dedup_key)}\n"
            )
            findings.append(Finding(dedup_key, title, body, ("upstream-release", "upstream:fabric")))

    return findings, ", ".join(status_parts)


def evaluate_quilt(
    pinned_mc: str,
    pinned_fabric_loader: str,
    verified_quilt_loader: str,
    meta_loaders: list[dict[str, Any]],
    meta_games: list[dict[str, Any]],
    get_provided_fabricloader: Any,
) -> tuple[list[Finding], str]:
    findings: list[Finding] = []
    stable_loaders = [
        str(entry.get("version", "")).strip()
        for entry in meta_loaders
        if entry.get("version") and not is_prerelease(str(entry["version"])) and semver_key(str(entry["version"]))
    ]
    latest_loader = max(stable_loaders, key=semver_key) if stable_loaders else ""
    provides_fl = get_provided_fabricloader(latest_loader) if latest_loader else None

    stable_games = {
        str(g.get("version", "")).strip()
        for g in meta_games
        if g.get("stable") is True and is_stable_mc_version(str(g.get("version", "")))
    }
    mc_supported_in_meta = pinned_mc in stable_games
    fl_parts = semver_key(pinned_fabric_loader)
    fl_minor_floor = (fl_parts[0], fl_parts[1], 0) if len(fl_parts) >= 2 else (0, 0, 0)
    fl_compat = bool(provides_fl and semver_key(provides_fl) >= fl_minor_floor)

    summary = (
        f"latest_full={latest_loader or '(none)'} "
        f"provides_fabricloader={provides_fl or 'unknown'} "
        f"mc_{pinned_mc}_in_meta={mc_supported_in_meta}"
    )

    if latest_loader and semver_key(latest_loader) > semver_key(verified_quilt_loader):
        dedup_key = f"quilt-loader:{latest_loader}"
        title = f"Upstream Quilt Loader full release available: {latest_loader}"
        compat_note = (
            f"satisfies Fabric Loader `>={fl_minor_floor[0]}.{fl_minor_floor[1]}.0` (unblocks standard `fabric-api` on MC `{pinned_mc}`)"
            if fl_compat
            else f"still below Fabric Loader `>={fl_minor_floor[0]}.{fl_minor_floor[1]}.0` (verify against `fabric-api` dependency floor)"
        )
        body = (
            f"A newer full release of **Quilt Loader** is available (note: QSL/QFAPI are discontinued; Quilt Loader runs standard Fabric mods + standard `fabric-api`).\n\n"
            f"- **Last verified Quilt Loader:** `{verified_quilt_loader}`\n"
            f"- **Latest full release:** `{latest_loader}`\n"
            f"- **Provides `fabricloader`:** `{provides_fl or 'unknown'}` — {compat_note}\n"
            f"- **Minecraft `{pinned_mc}` listed as stable in Quilt Meta:** `{'yes' if mc_supported_in_meta else 'no'}`\n\n"
            f"### Update checklist\n"
            f"1. Test `stonyperms-java-fabric-*.jar` + standard `fabric-api` on Quilt Loader `{latest_loader}`.\n"
            f"2. Update `VERIFIED_QUILT_LOADER` in `scripts/check-upstream.py`, `docs/limitations.md`, and storefront notes.\n"
            f"3. Run `./gradlew :fabric:test --no-daemon` and `./scripts/check-family-parity.sh`.\n\n"
            f"{marker_comment(dedup_key)}\n"
        )
        findings.append(Finding(dedup_key, title, body, ("upstream-release", "upstream:quilt")))

    if mc_supported_in_meta and fl_compat:
        dedup_key = f"quilt-game:{pinned_mc}"
        title = f"Upstream Quilt Meta now lists Minecraft {pinned_mc} as stable"
        body = (
            f"**Quilt Meta** (`meta.quiltmc.org/v3/versions/game`) now lists Minecraft **`{pinned_mc}`** as a stable game version "
            f"and Quilt Loader `{latest_loader or 'unknown'}` provides `fabricloader {provides_fl or 'unknown'}` "
            f"(satisfying `>={fl_minor_floor[0]}.{fl_minor_floor[1]}.0`).\n\n"
            f"### Update checklist\n"
            f"1. Run `./scripts/live-smoke.sh --build --chaos velocity quilt` on Minecraft `{pinned_mc}`.\n"
            f"2. Update `docs/limitations.md`, `scripts/generate-storefronts.sh`, and `web/` once Quilt `{pinned_mc}` support is verified.\n\n"
            f"{marker_comment(dedup_key)}\n"
        )
        findings.append(Finding(dedup_key, title, body, ("upstream-release", "upstream:quilt")))

    return findings, summary


def neoforge_mc_tuple(ver: str) -> tuple[int, int, int] | None:
    """Extract normalized (mc_major, mc_minor, mc_patch) from a NeoForge 26.x+ version."""
    parts = semver_key(ver)
    if len(parts) < 4:
        return None
    return (parts[0], parts[1], parts[2])


def format_mc_tuple(t: tuple[int, int, int]) -> str:
    return f"{t[0]}.{t[1]}" if t[2] == 0 else f"{t[0]}.{t[1]}.{t[2]}"


def evaluate_neoforge(
    pinned_mc: str,
    pinned_neoforge: str,
    all_maven_versions: list[str],
) -> tuple[list[Finding], str]:
    findings: list[Finding] = []
    pinned_mc_t = mc_tuple3(pinned_mc)
    full_releases = [v for v in all_maven_versions if not is_prerelease(v) and neoforge_mc_tuple(v) is not None]

    # 1. Graduation from prerelease (-beta/-alpha) on pinned_mc
    on_pinned = [v for v in full_releases if neoforge_mc_tuple(v) == pinned_mc_t]
    status_parts: list[str] = []
    if on_pinned:
        latest_on_pinned = max(on_pinned, key=semver_key)
        status_parts.append(f"{pinned_mc}={latest_on_pinned}")
        if is_prerelease(pinned_neoforge):
            dedup_key = f"neoforge:stable-{pinned_mc}"
            title = f"Upstream NeoForge {pinned_mc} graduated to full release ({latest_on_pinned})"
            body = (
                f"**NeoForge** published its first **non-beta full release** for Minecraft **`{pinned_mc}`**.\n\n"
                f"- **Pinned in `neoforge/build.gradle.kts`:** `{pinned_neoforge}` (prerelease)\n"
                f"- **Latest full release:** `{latest_on_pinned}`\n\n"
                f"### Update checklist\n"
                f"1. Bump `neoForgeVersion` in `neoforge/build.gradle.kts` to `{latest_on_pinned}`.\n"
                f"2. Update beta caveats in `docs/limitations.md` and `scripts/generate-storefronts.sh`.\n"
                f"3. Run `./gradlew :neoforge:test :neoforge:build --no-daemon` and `./scripts/live-smoke.sh velocity neoforge`.\n"
                f"4. Run `./scripts/check-family-parity.sh`.\n\n"
                f"{marker_comment(dedup_key)}\n"
            )
            findings.append(Finding(dedup_key, title, body, ("upstream-release", "upstream:neoforge")))
    else:
        status_parts.append(f"{pinned_mc}=(prerelease only)")

    # 2. First full release on a newer stable MC line (> pinned_mc)
    newer_full = [v for v in full_releases if (neoforge_mc_tuple(v) or (0, 0, 0)) > pinned_mc_t]
    if newer_full:
        latest_newer = max(newer_full, key=semver_key)
        newer_mc_t = neoforge_mc_tuple(latest_newer)
        assert newer_mc_t is not None
        newer_mc_str = format_mc_tuple(newer_mc_t)
        status_parts.append(f"newer={latest_newer}")
        dedup_key = f"neoforge:stable-{newer_mc_str}"
        title = f"Upstream NeoForge full release available for Minecraft {newer_mc_str} ({latest_newer})"
        body = (
            f"**NeoForge** published a full release for newer Minecraft line **`{newer_mc_str}`**.\n\n"
            f"- **Pinned in `neoforge/build.gradle.kts`:** `{pinned_neoforge}` (MC `{pinned_mc}`)\n"
            f"- **Latest full release:** `{latest_newer}`\n\n"
            f"### Update checklist\n"
            f"1. Update `minecraftVersion` and `neoForgeVersion` in `neoforge/build.gradle.kts` to `{newer_mc_str}` / `{latest_newer}`.\n"
            f"2. Run `./gradlew :neoforge:test :neoforge:build --no-daemon` and `./scripts/live-smoke.sh velocity neoforge`.\n"
            f"3. Regenerate storefronts (`./scripts/generate-storefronts.sh`) and run `./scripts/check-family-parity.sh`.\n\n"
            f"{marker_comment(dedup_key)}\n"
        )
        findings.append(Finding(dedup_key, title, body, ("upstream-release", "upstream:neoforge")))

    return findings, ", ".join(status_parts)


def evaluate_maven_full_release(
    component: str,
    display_name: str,
    pin_file: str,
    pinned_ver: str,
    all_versions: list[str],
    label: str,
    verify_cmd: str,
) -> tuple[Finding | None, str]:
    full = [v for v in all_versions if not is_prerelease(v) and semver_key(v)]
    if not full:
        return None, "(no full release)"
    latest = max(full, key=semver_key)
    pinned_is_pre = is_prerelease(pinned_ver)
    newer = semver_key(latest) > semver_key(pinned_ver) or (
        pinned_is_pre and semver_key(latest) == semver_key(pinned_ver)
    )
    if not newer or latest == pinned_ver:
        return None, latest

    dedup_key = f"{component}:{latest}"
    title = f"Upstream {display_name} full release available: {latest}"
    body = (
        f"A newer full release of **{display_name}** is available.\n\n"
        f"- **Pinned in `{pin_file}`:** `{pinned_ver}`\n"
        f"- **Latest full release:** `{latest}`\n\n"
        f"### Update checklist\n"
        f"1. Bump the version pin in `{pin_file}` to `{latest}`.\n"
        f"2. Run `{verify_cmd}`.\n\n"
        f"{marker_comment(dedup_key)}\n"
    )
    return Finding(dedup_key, title, body, ("upstream-release", label)), latest


# --- GitHub Issue creation & deduplication ---


def ensure_label(repo: str, token: str, name: str) -> None:
    color, desc = LABEL_DEFS.get(name, ("1d76db", "Upstream release notification"))
    enc = urllib.parse.quote(name, safe="")
    status, _ = github_request("GET", f"{API_BASE}/repos/{repo}/labels/{enc}", token=token)
    if status == 404:
        github_request(
            "POST",
            f"{API_BASE}/repos/{repo}/labels",
            token=token,
            payload={"name": name, "color": color, "description": desc},
        )


def issue_exists(repo: str, token: str, finding: Finding) -> bool:
    marker_phrase = f"{MARKER_PREFIX} {finding.dedup_key}"
    query = urllib.parse.quote(f'repo:{repo} is:issue "{marker_phrase}"', safe="")
    try:
        status, data = github_request("GET", f"{API_BASE}/search/issues?q={query}&per_page=5", token=token)
        if status == 200 and isinstance(data, dict) and int(data.get("total_count", 0)) > 0:
            return True
    except RuntimeError as exc:
        print(f"WARN: GitHub search dedup fell back to repo issues scan: {exc}", file=sys.stderr)

    marker_html = marker_comment(finding.dedup_key)
    enc_label = urllib.parse.quote(finding.labels[-1], safe="")
    status, issues = github_request(
        "GET",
        f"{API_BASE}/repos/{repo}/issues?state=all&labels={enc_label}&per_page=100",
        token=token,
    )
    if status != 200 or not isinstance(issues, list):
        return False
    for issue in issues:
        if marker_html in str(issue.get("body") or ""):
            return True
        if str(issue.get("title") or "") == finding.title:
            return True
    return False


def report_finding(repo: str, token: str, finding: Finding, dry_run: bool) -> None:
    label_list = ", ".join(finding.labels)
    if dry_run:
        print(f"[dry-run] Would open issue [{label_list}] ({finding.dedup_key}): {finding.title}")
        return
    for label in finding.labels:
        ensure_label(repo, token, label)
    if issue_exists(repo, token, finding):
        print(f"Issue already exists ({finding.dedup_key}): {finding.title}")
        return
    github_request(
        "POST",
        f"{API_BASE}/repos/{repo}/issues",
        token=token,
        payload={
            "title": finding.title,
            "body": (
                "> **Autonomous Updater Playbook:** Follow [`docs/updater-playbook.md`](docs/updater-playbook.md) "
                "end-to-end (triage, recipes, zero-human-testing verification tiers, parity, and pitfall registry updates).\n\n"
                + finding.body
            ),
            "labels": list(finding.labels),
        },
    )
    print(f"Opened issue [{label_list}] ({finding.dedup_key}): {finding.title}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Watch Java/Minecraft platform full releases.")
    parser.add_argument("--dry-run", action="store_true", help="Print findings without creating GitHub issues.")
    args = parser.parse_args(argv)

    token = os.environ.get("GITHUB_TOKEN") or ""
    repo = os.environ.get("GITHUB_REPOSITORY", "andreisugu/stonyperms-java")

    pinned_mc = extract_gradle_val("fabric/build.gradle.kts", "minecraftVersion")
    pinned_paper = extract_gradle_val("paper/build.gradle.kts", "paperApiVersion")
    pinned_papi = extract_gradle_val("paper/build.gradle.kts", "placeholderApiVersion")
    pinned_fabric_loader = extract_gradle_val("fabric/build.gradle.kts", "loaderVersion")
    pinned_fabric_api = extract_gradle_val("fabric/build.gradle.kts", "fabricApiVersion")
    pinned_fperms = extract_gradle_dep_version("fabric/build.gradle.kts", "me.lucko:fabric-permissions-api")
    pinned_neoforge = extract_gradle_val("neoforge/build.gradle.kts", "neoForgeVersion")
    pinned_velocity = extract_gradle_val("velocity/build.gradle.kts", "velocityApiVersion")

    findings: list[Finding] = []
    errors: list[str] = []
    latest_mc_release = pinned_mc

    # 1. Mojang Minecraft full release
    try:
        manifest = fetch_json("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json")
        f, latest_mc_release = evaluate_minecraft(pinned_mc, manifest)
        print(f"Minecraft               pinned={pinned_mc}  latest_full={latest_mc_release}")
        if f:
            findings.append(f)
    except Exception as exc:
        errors.append(f"Minecraft: {exc}")
        print(f"ERROR: Minecraft check failed: {exc}", file=sys.stderr)

    # 2. Velocity (PaperMC Fill v3 STABLE)
    try:
        vel_proj = fetch_json("https://fill.papermc.io/v3/projects/velocity")
        vel_vers = [v for grp in vel_proj.get("versions", {}).values() for v in grp]
        f, latest_vel = evaluate_velocity(
            pinned_velocity,
            vel_vers,
            lambda v: fetch_json(f"https://fill.papermc.io/v3/projects/velocity/versions/{urllib.parse.quote(v, safe='')}/builds"),
        )
        print(f"Velocity                pinned={pinned_velocity}  latest_full={latest_vel}")
        if f:
            findings.append(f)
    except Exception as exc:
        errors.append(f"Velocity: {exc}")
        print(f"ERROR: Velocity check failed: {exc}", file=sys.stderr)

    # 3. Paper (PaperMC Fill v3 STABLE graduation + newer MC line)
    try:
        paper_proj = fetch_json("https://fill.papermc.io/v3/projects/paper")
        paper_fill_vers = [v for grp in paper_proj.get("versions", {}).values() for v in grp]
        paper_maven = maven_versions(
            "https://repo.papermc.io/repository/maven-public/io/papermc/paper/paper-api/maven-metadata.xml"
        )
        fs, paper_status = evaluate_paper(
            pinned_mc,
            pinned_paper,
            paper_fill_vers,
            lambda mc: fetch_json(f"https://fill.papermc.io/v3/projects/paper/versions/{urllib.parse.quote(mc, safe='')}/builds"),
            maven_paper_versions=paper_maven,
        )
        print(f"Paper                   pinned={pinned_paper}  status={paper_status}")
        findings.extend(fs)
    except Exception as exc:
        errors.append(f"Paper: {exc}")
        print(f"ERROR: Paper check failed: {exc}", file=sys.stderr)

    # 4. Folia (PaperMC Fill v3 STABLE on pinned_mc or newer)
    try:
        folia_proj = fetch_json("https://fill.papermc.io/v3/projects/folia")
        folia_vers = [v for grp in folia_proj.get("versions", {}).values() for v in grp]
        f, folia_status = evaluate_folia(
            pinned_mc,
            folia_vers,
            lambda mc: fetch_json(f"https://fill.papermc.io/v3/projects/folia/versions/{urllib.parse.quote(mc, safe='')}/builds"),
        )
        print(f"Folia                   target>={pinned_mc}  status={folia_status}")
        if f:
            findings.append(f)
    except Exception as exc:
        errors.append(f"Folia: {exc}")
        print(f"ERROR: Folia check failed: {exc}", file=sys.stderr)

    # 5. Fabric Loader (`meta.fabricmc.net` stable == true)
    try:
        fl_meta = fetch_json("https://meta.fabricmc.net/v2/versions/loader")
        f, latest_fl = evaluate_fabric_loader(pinned_fabric_loader, fl_meta)
        print(f"Fabric Loader           pinned={pinned_fabric_loader}  latest_full={latest_fl}")
        if f:
            findings.append(f)
    except Exception as exc:
        errors.append(f"Fabric Loader: {exc}")
        print(f"ERROR: Fabric Loader check failed: {exc}", file=sys.stderr)

    # 6. Fabric API (Modrinth version_type == "release")
    try:
        def modrinth_fapi(mc: str) -> list[dict[str, Any]]:
            q_loaders = urllib.parse.quote(json.dumps(["fabric"]))
            q_mc = urllib.parse.quote(json.dumps([mc]))
            return fetch_json(
                f"https://api.modrinth.com/v2/project/fabric-api/version?loaders={q_loaders}&game_versions={q_mc}"
            )

        on_pinned = modrinth_fapi(pinned_mc)
        newer_mc = (
            latest_mc_release
            if is_stable_mc_version(latest_mc_release) and mc_tuple3(latest_mc_release) > mc_tuple3(pinned_mc)
            else None
        )
        on_newer = modrinth_fapi(newer_mc) if newer_mc else None
        fs, fapi_status = evaluate_fabric_api(pinned_mc, pinned_fabric_api, on_pinned, newer_mc, on_newer)
        print(f"Fabric API              pinned={pinned_fabric_api}  latest_full={fapi_status}")
        findings.extend(fs)
    except Exception as exc:
        errors.append(f"Fabric API: {exc}")
        print(f"ERROR: Fabric API check failed: {exc}", file=sys.stderr)

    # 7. Quilt Loader + Quilt Meta (QSL/QFAPI discontinued; Quilt loads standard fabric-api)
    try:
        ql_meta = fetch_json("https://meta.quiltmc.org/v3/versions/loader")
        qg_meta = fetch_json("https://meta.quiltmc.org/v3/versions/game")

        def fetch_quilt_provides(ver: str) -> str | None:
            jar_url = (
                f"https://maven.quiltmc.org/repository/release/org/quiltmc/quilt-loader/"
                f"{urllib.parse.quote(ver, safe='')}/quilt-loader-{urllib.parse.quote(ver, safe='')}.jar"
            )
            return parse_quilt_provides_fabricloader(fetch_bytes(jar_url))

        fs, quilt_status = evaluate_quilt(
            pinned_mc,
            pinned_fabric_loader,
            VERIFIED_QUILT_LOADER,
            ql_meta,
            qg_meta,
            fetch_quilt_provides,
        )
        print(f"Quilt Loader            verified={VERIFIED_QUILT_LOADER}  {quilt_status}")
        findings.extend(fs)
    except Exception as exc:
        errors.append(f"Quilt Loader: {exc}")
        print(f"ERROR: Quilt Loader check failed: {exc}", file=sys.stderr)

    # 8. NeoForge (non-prerelease graduation + newer MC line)
    try:
        nf_vers = maven_versions("https://maven.neoforged.net/releases/net/neoforged/neoforge/maven-metadata.xml")
        fs, nf_status = evaluate_neoforge(pinned_mc, pinned_neoforge, nf_vers)
        print(f"NeoForge                pinned={pinned_neoforge}  status={nf_status}")
        findings.extend(fs)
    except Exception as exc:
        errors.append(f"NeoForge: {exc}")
        print(f"ERROR: NeoForge check failed: {exc}", file=sys.stderr)

    # 9. fabric-permissions-api (Maven Central)
    try:
        fp_vers = maven_versions("https://repo1.maven.org/maven2/me/lucko/fabric-permissions-api/maven-metadata.xml")
        f, latest_fp = evaluate_maven_full_release(
            component="fabric-permissions-api",
            display_name="fabric-permissions-api",
            pin_file="fabric/build.gradle.kts",
            pinned_ver=pinned_fperms,
            all_versions=fp_vers,
            label="upstream:fabric-permissions-api",
            verify_cmd="./gradlew :fabric:test :fabric:build --no-daemon",
        )
        print(f"fabric-permissions-api  pinned={pinned_fperms}  latest_full={latest_fp}")
        if f:
            findings.append(f)
    except Exception as exc:
        errors.append(f"fabric-permissions-api: {exc}")
        print(f"ERROR: fabric-permissions-api check failed: {exc}", file=sys.stderr)

    # 10. PlaceholderAPI (HelpChat Maven)
    try:
        papi_vers = maven_versions("https://repo.extendedclip.com/releases/me/clip/placeholderapi/maven-metadata.xml")
        f, latest_papi = evaluate_maven_full_release(
            component="placeholderapi",
            display_name="PlaceholderAPI",
            pin_file="paper/build.gradle.kts",
            pinned_ver=pinned_papi,
            all_versions=papi_vers,
            label="upstream:placeholderapi",
            verify_cmd="./gradlew :paper:test :paper:build --no-daemon",
        )
        print(f"PlaceholderAPI          pinned={pinned_papi}  latest_full={latest_papi}")
        if f:
            findings.append(f)
    except Exception as exc:
        errors.append(f"PlaceholderAPI: {exc}")
        print(f"ERROR: PlaceholderAPI check failed: {exc}", file=sys.stderr)

    if findings:
        for finding in findings:
            report_finding(repo, token, finding, dry_run=args.dry_run)
    else:
        print("Up to date (no new full releases).")

    if errors:
        print(f"Upstream watch completed with {len(errors)} check error(s):", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    return 0


if __name__ == "__main__":
    sys.exit(main())

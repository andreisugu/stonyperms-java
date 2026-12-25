#!/usr/bin/env python3
"""Watch Minecraft and Java platform upstreams for StonyPerms Java.

Run daily by .github/workflows/upstream-watch.yml. Checks upstream releases
against the pins in Gradle build files and opens labeled GitHub issues when:
  * Mojang publishes a newer stable Minecraft release than fabric/build.gradle.kts
  * Paper API publishes a newer build on our MC line (or newer MC line)
  * Folia publishes a release matching our target MC line (enabling live Folia smoke tests)
  * Fabric Loader or Fabric API publishes a newer version for our MC line
  * Quilted Fabric API (QFAPI/QSL) publishes a version supporting our MC line
  * NeoForge publishes a newer build for our MC line
  * Velocity publishes a newer version than velocity/build.gradle.kts

Existing issues (open or closed) with the same title are treated as already
reported.

Usage:
  python3 scripts/check-upstream.py [--dry-run]
"""

from __future__ import annotations

import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any

API_BASE = "https://api.github.com"
REPO_ROOT = Path(__file__).resolve().parent.parent
DRY_RUN = "--dry-run" in sys.argv[1:]
UA = "stonyperms-java-upstream-watch/1.0"


def fetch_text(url: str) -> str:
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=30) as resp:
        return resp.read().decode("utf-8", errors="replace")


def fetch_json(url: str) -> Any:
    return json.loads(fetch_text(url))


def github_request(
    method: str,
    url: str,
    token: str | None = None,
    payload: dict[str, Any] | None = None,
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
    req = urllib.request.Request(url, data=body, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            raw = resp.read()
            return resp.status, (json.loads(raw.decode("utf-8")) if raw else None)
    except urllib.error.HTTPError as err:
        if err.code == 404:
            return 404, None
        detail = err.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"GitHub API {method} {url} failed ({err.code}): {detail}") from err


def extract_gradle_val(rel_path: str, var_name: str) -> str:
    text = (REPO_ROOT / rel_path).read_text(encoding="utf-8")
    m = re.search(rf'val\s+{re.escape(var_name)}\s*=\s*"([^"]+)"', text)
    if not m:
        raise RuntimeError(f"Could not find val {var_name} in {rel_path}")
    return m.group(1)


def maven_versions(url: str) -> list[str]:
    root = ET.fromstring(fetch_text(url))
    return [el.text.strip() for el in root.findall("./versioning/versions/version") if el.text]


def version_key(ver: str) -> tuple[int, ...]:
    return tuple(int(p) for p in re.findall(r"\d+", ver))


def ensure_label(repo: str, token: str, name: str, color: str, desc: str) -> None:
    enc = urllib.parse.quote(name, safe="")
    status, _ = github_request("GET", f"{API_BASE}/repos/{repo}/labels/{enc}", token=token)
    if status == 404:
        github_request(
            "POST",
            f"{API_BASE}/repos/{repo}/labels",
            token=token,
            payload={"name": name, "color": color, "description": desc},
        )


def issue_exists(repo: str, token: str, title: str, label: str) -> bool:
    enc_label = urllib.parse.quote(label, safe="")
    status, issues = github_request(
        "GET",
        f"{API_BASE}/repos/{repo}/issues?state=all&labels={enc_label}&per_page=100",
        token=token,
    )
    if status != 200 or not isinstance(issues, list):
        return False
    return any(i.get("title") == title for i in issues)


def report_update(
    repo: str,
    token: str,
    title: str,
    body: str,
    label: str = "upstream-update",
    color: str = "1d76db",
    desc: str = "Upstream Minecraft or platform dependency update",
) -> None:
    if DRY_RUN:
        print(f"[dry-run] Would open issue [{label}]: {title}")
        return
    ensure_label(repo, token, label, color, desc)
    if issue_exists(repo, token, title, label):
        print(f"Issue already exists: {title}")
        return
    github_request(
        "POST",
        f"{API_BASE}/repos/{repo}/issues",
        token=token,
        payload={"title": title, "body": body, "labels": [label]},
    )
    print(f"Opened issue [{label}]: {title}")


def main() -> int:
    token = os.environ.get("GITHUB_TOKEN") or ""
    repo = os.environ.get("GITHUB_REPOSITORY", "andreisugu/stonyperms-java")

    pinned_mc = extract_gradle_val("fabric/build.gradle.kts", "minecraftVersion")
    pinned_paper = extract_gradle_val("paper/build.gradle.kts", "paperApiVersion")
    pinned_fabric_loader = extract_gradle_val("fabric/build.gradle.kts", "loaderVersion")
    pinned_fabric_api = extract_gradle_val("fabric/build.gradle.kts", "fabricApiVersion")
    pinned_neoforge = extract_gradle_val("neoforge/build.gradle.kts", "neoForgeVersion")
    pinned_velocity = extract_gradle_val("velocity/build.gradle.kts", "velocityApiVersion")

    findings: list[tuple[str, str, str]] = []  # (label, title, body)

    # 1. Mojang latest Minecraft release
    try:
        manifest = fetch_json("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json")
        latest_mc = manifest.get("latest", {}).get("release", "")
        print(f"Minecraft   pinned={pinned_mc}  latest={latest_mc}")
        if latest_mc and latest_mc != pinned_mc and version_key(latest_mc) > version_key(pinned_mc):
            findings.append((
                "upstream-mc",
                f"Upstream Minecraft release available: {latest_mc}",
                f"Mojang published Minecraft `{latest_mc}` (currently pinned to `{pinned_mc}`).\n\n"
                f"Check Paper, Folia, Fabric API, Quilt QFAPI, NeoForge, Velocity, Gate, and Pumpkin "
                f"before bumping `stonyperms-java`, storefronts, and web docs.",
            ))
    except Exception as exc:
        print(f"WARN: Mojang check failed: {exc}", file=sys.stderr)

    # 2. Paper API on pinned MC line
    try:
        paper_vers = [
            v for v in maven_versions(
                "https://repo.papermc.io/repository/maven-public/io/papermc/paper/paper-api/maven-metadata.xml"
            )
            if v.startswith(f"{pinned_mc}.")
        ]
        latest_paper = paper_vers[-1] if paper_vers else ""
        print(f"Paper API   pinned={pinned_paper}  latest({pinned_mc})={latest_paper}")
        if latest_paper and latest_paper != pinned_paper:
            # Only alert when Paper leaves beta/alpha or jumps significantly (>= +10 builds)
            cur_build = int(re.search(r"build\.(\d+)", pinned_paper).group(1)) if re.search(r"build\.(\d+)", pinned_paper) else 0
            new_build = int(re.search(r"build\.(\d+)", latest_paper).group(1)) if re.search(r"build\.(\d+)", latest_paper) else 0
            stability_changed = ("-alpha" in pinned_paper or "-beta" in pinned_paper) and not (
                "-alpha" in latest_paper or "-beta" in latest_paper
            )
            if stability_changed or new_build >= cur_build + 10:
                findings.append((
                    "upstream-update",
                    f"Upstream Paper API update available: {latest_paper}",
                    f"- **Pinned:** `{pinned_paper}`\n- **Latest on `{pinned_mc}`:** `{latest_paper}`\n\n"
                    f"Update `paper/build.gradle.kts`, run `./gradlew :paper:test` and `./scripts/live-smoke.sh velocity paper`.",
                ))
    except Exception as exc:
        print(f"WARN: Paper check failed: {exc}", file=sys.stderr)

    # 3. Folia support on our MC line
    try:
        folia = fetch_json("https://fill.papermc.io/v3/projects/folia")
        folia_versions = [v for group in folia.get("versions", {}).values() for v in group]
        latest_folia = sorted(folia_versions, key=version_key)[-1] if folia_versions else ""
        print(f"Folia       target={pinned_mc}  latest={latest_folia}")
        if pinned_mc in folia_versions:
            findings.append((
                "upstream-folia",
                f"Upstream Folia {pinned_mc} is now available for live smoke testing",
                f"PaperMC Fill v3 now publishes Folia `{pinned_mc}` (all versions: `{', '.join(folia_versions[:6])}`).\n\n"
                f"Add a live Folia `{pinned_mc}` boot phase to `scripts/live-smoke.sh` and update `docs/limitations.md`.",
            ))
    except Exception as exc:
        print(f"WARN: Folia check failed: {exc}", file=sys.stderr)

    # 4. Fabric Loader & Fabric API
    try:
        fapi_vers = [
            v for v in maven_versions("https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/maven-metadata.xml")
            if v.endswith(f"+{pinned_mc}")
        ]
        latest_fapi = fapi_vers[-1] if fapi_vers else ""
        print(f"Fabric API  pinned={pinned_fabric_api}  latest({pinned_mc})={latest_fapi}")
        if latest_fapi and latest_fapi != pinned_fabric_api:
            findings.append((
                "upstream-update",
                f"Upstream Fabric API update available: {latest_fapi}",
                f"- **Pinned:** `{pinned_fabric_api}`\n- **Latest on `{pinned_mc}`:** `{latest_fapi}`\n\n"
                f"Update `fabric/build.gradle.kts` and run `./scripts/live-smoke.sh velocity fabric`.",
            ))

        fl_vers = maven_versions("https://maven.fabricmc.net/net/fabricmc/fabric-loader/maven-metadata.xml")
        latest_fl = fl_vers[-1] if fl_vers else ""
        print(f"Fabric Ldr  pinned={pinned_fabric_loader}  latest={latest_fl}")
        if latest_fl and latest_fl != pinned_fabric_loader and version_key(latest_fl) > version_key(pinned_fabric_loader):
            findings.append((
                "upstream-update",
                f"Upstream Fabric Loader update available: {latest_fl}",
                f"- **Pinned:** `{pinned_fabric_loader}`\n- **Latest:** `{latest_fl}`\n",
            ))
    except Exception as exc:
        print(f"WARN: Fabric check failed: {exc}", file=sys.stderr)

    # 5. Quilted Fabric API (Modrinth project qvIfYCYJ) for our MC line
    try:
        qfapi_url = (
            "https://api.modrinth.com/v2/project/qvIfYCYJ/version"
            f"?game_versions={urllib.parse.quote(json.dumps([pinned_mc]))}"
        )
        qfapi_vers = fetch_json(qfapi_url)
        print(f"Quilt QFAPI target={pinned_mc}  matching_versions={len(qfapi_vers)}")
        if qfapi_vers:
            top = qfapi_vers[0].get("version_number", "unknown")
            findings.append((
                "upstream-quilt",
                f"Upstream Quilted Fabric API for Minecraft {pinned_mc} is available ({top})",
                f"QFAPI published `{top}` for Minecraft `{pinned_mc}` on Modrinth.\n\n"
                f"Add a live Quilt Loader + QFAPI smoke phase to `scripts/live-smoke.sh` and update `docs/limitations.md`.",
            ))
    except Exception as exc:
        print(f"WARN: Quilt QFAPI check failed: {exc}", file=sys.stderr)

    # 6. NeoForge on pinned MC line
    try:
        nf_vers = [
            v for v in maven_versions("https://maven.neoforged.net/releases/net/neoforged/neoforge/maven-metadata.xml")
            if v.startswith(f"{pinned_mc}.")
        ]
        latest_nf = nf_vers[-1] if nf_vers else ""
        print(f"NeoForge    pinned={pinned_neoforge}  latest({pinned_mc})={latest_nf}")
        if latest_nf and latest_nf != pinned_neoforge:
            findings.append((
                "upstream-update",
                f"Upstream NeoForge update available: {latest_nf}",
                f"- **Pinned:** `{pinned_neoforge}`\n- **Latest on `{pinned_mc}`:** `{latest_nf}`\n\n"
                f"Update `neoforge/build.gradle.kts`, run `./gradlew :neoforge:test` and `./scripts/live-smoke.sh velocity neoforge`.",
            ))
    except Exception as exc:
        print(f"WARN: NeoForge check failed: {exc}", file=sys.stderr)

    # 7. Velocity
    try:
        vel = fetch_json("https://fill.papermc.io/v3/projects/velocity")
        vel_vers = [v for group in vel.get("versions", {}).values() for v in group if "SNAPSHOT" not in v]
        latest_vel = sorted(vel_vers, key=version_key)[-1] if vel_vers else ""
        print(f"Velocity    pinned={pinned_velocity}  latest={latest_vel}")
        if latest_vel and latest_vel != pinned_velocity and version_key(latest_vel) > version_key(pinned_velocity):
            findings.append((
                "upstream-update",
                f"Upstream Velocity release available: {latest_vel}",
                f"- **Pinned:** `{pinned_velocity}`\n- **Latest:** `{latest_vel}`\n\n"
                f"Update `velocity/build.gradle.kts` and run `./scripts/live-smoke.sh velocity`.",
            ))
    except Exception as exc:
        print(f"WARN: Velocity check failed: {exc}", file=sys.stderr)

    for label, title, body in findings:
        report_update(repo, token, title, body, label=label)

    return 0


if __name__ == "__main__":
    sys.exit(main())

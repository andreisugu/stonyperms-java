#!/usr/bin/env python3
"""
publish-curseforge.py - upload StonyPerms Fabric/Quilt and NeoForge jars to CurseForge.

Reads live Minecraft and Java version pins directly from Gradle build scripts,
resolves the corresponding CurseForge game/loader/environment/Java version IDs
via https://minecraft.curseforge.com/api/game/version-types and /versions, and
uploads both mod jars to the unified CurseForge Mods project.

Requires CURSEFORGE_TOKEN in the environment (never printed or logged).
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import urllib.error
import urllib.request
import uuid
from pathlib import Path

API_BASE = "https://minecraft.curseforge.com/api"
USER_AGENT = "stonyperms-release-publisher/1.0"
EXCLUDED_MC_TYPE_IDS = {1, 2, 615, 68441, 75208, 76994}


def redact(text: str, token: str) -> str:
    if token:
        return text.replace(token, "[REDACTED]")
    return text


def extract_regex(path: Path, pattern: str, label: str) -> str:
    content = path.read_text(encoding="utf-8")
    match = re.search(pattern, content, re.MULTILINE)
    if not match:
        raise RuntimeError(f"failed to extract {label} from {path}")
    return match.group(1).strip()


def api_get_json(endpoint: str, token: str) -> list[dict]:
    req = urllib.request.Request(
        f"{API_BASE}{endpoint}",
        headers={
            "X-Api-Token": token,
            "Accept": "application/json",
            "User-Agent": USER_AGENT,
        },
        method="GET",
    )
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        body = redact(exc.read().decode("utf-8", errors="replace"), token)
        raise RuntimeError(f"GET {endpoint} failed with HTTP {exc.code}: {body}") from None
    except urllib.error.URLError as exc:
        raise RuntimeError(f"GET {endpoint} failed: {redact(str(exc), token)}") from None


def resolve_type_id(version_types: list[dict], slug: str, name: str, fallback: int) -> int:
    for entry in version_types:
        if str(entry.get("slug", "")).lower() == slug or str(entry.get("name", "")).lower() == name.lower():
            return int(entry["id"])
    return fallback


def resolve_version_id(versions: list[dict], type_id: int, exact_name: str) -> int:
    for entry in versions:
        if int(entry.get("gameVersionTypeID", -1)) == type_id and entry.get("name") == exact_name:
            return int(entry["id"])
    raise RuntimeError(f"could not resolve CurseForge version '{exact_name}' under type {type_id}")


def resolve_mc_mod_version_id(version_types: list[dict], versions: list[dict], mc_ver: str) -> int:
    parts = mc_ver.split(".")
    minor = ".".join(parts[:2]) if len(parts) >= 2 else mc_ver
    desired_names = {minor.lower(), f"minecraft {minor}".lower()}

    type_by_id = {int(t["id"]): t for t in version_types}
    preferred_type_ids = {
        int(t["id"])
        for t in version_types
        if int(t["id"]) not in EXCLUDED_MC_TYPE_IDS
        and str(t.get("name", "")).strip().lower() in desired_names
        and "bukkit" not in str(t.get("slug", "")).lower()
        and "addon" not in str(t.get("slug", "")).lower()
    }

    for entry in versions:
        if entry.get("name") == mc_ver and int(entry.get("gameVersionTypeID", -1)) in preferred_type_ids:
            return int(entry["id"])

    # Fallback: match any minecraft-* version type excluding Bukkit/Addons/Modloader/Java/Environment.
    for entry in versions:
        if entry.get("name") != mc_ver:
            continue
        tid = int(entry.get("gameVersionTypeID", -1))
        if tid in EXCLUDED_MC_TYPE_IDS:
            continue
        slug = str(type_by_id.get(tid, {}).get("slug", "")).lower()
        if slug.startswith("minecraft-") and "bukkit" not in slug and "addon" not in slug:
            return int(entry["id"])

    raise RuntimeError(
        f"could not resolve CurseForge Mods Minecraft version '{mc_ver}' "
        f"(preferred types: {sorted(preferred_type_ids)})"
    )


def determine_release_type(version: str) -> str:
    lower = version.lower()
    if "-alpha" in lower:
        return "alpha"
    if "-beta" in lower or "-rc" in lower:
        return "beta"
    return "release"


def encode_multipart(metadata: dict, file_path: Path) -> tuple[bytes, str]:
    boundary = f"----stonyperms-{uuid.uuid4().hex}"
    meta_bytes = json.dumps(metadata, ensure_ascii=False).encode("utf-8")
    file_bytes = file_path.read_bytes()

    parts = [
        f"--{boundary}\r\n".encode("ascii"),
        b'Content-Disposition: form-data; name="metadata"\r\n',
        b"Content-Type: application/json; charset=utf-8\r\n\r\n",
        meta_bytes,
        b"\r\n",
        f"--{boundary}\r\n".encode("ascii"),
        f'Content-Disposition: form-data; name="file"; filename="{file_path.name}"\r\n'.encode("utf-8"),
        b"Content-Type: application/java-archive\r\n\r\n",
        file_bytes,
        b"\r\n",
        f"--{boundary}--\r\n".encode("ascii"),
    ]
    return b"".join(parts), f"multipart/form-data; boundary={boundary}"


def upload_file(project_id: str, metadata: dict, file_path: Path, token: str) -> int:
    body, content_type = encode_multipart(metadata, file_path)
    endpoint = f"/projects/{project_id}/upload-file"
    req = urllib.request.Request(
        f"{API_BASE}{endpoint}",
        data=body,
        headers={
            "X-Api-Token": token,
            "Content-Type": content_type,
            "Accept": "application/json",
            "User-Agent": USER_AGENT,
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=120) as resp:
            payload = json.loads(resp.read().decode("utf-8"))
            if "id" not in payload:
                raise RuntimeError(f"unexpected CurseForge response for {file_path.name}: {payload}")
            return int(payload["id"])
    except urllib.error.HTTPError as exc:
        err_body = redact(exc.read().decode("utf-8", errors="replace"), token)
        raise RuntimeError(
            f"POST {endpoint} for {file_path.name} failed with HTTP {exc.code}: {err_body}"
        ) from None
    except urllib.error.URLError as exc:
        raise RuntimeError(
            f"POST {endpoint} for {file_path.name} failed: {redact(str(exc), token)}"
        ) from None


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Upload StonyPerms Fabric/Quilt and NeoForge jars to CurseForge."
    )
    parser.add_argument("--project-id", required=True, help="Numeric CurseForge project ID")
    parser.add_argument("--version", required=True, help="Release version without leading v (e.g. 0.5.8)")
    parser.add_argument("--dist", required=True, help="Directory containing release jars")
    parser.add_argument("--changelog", required=True, help="Path to Markdown changelog file")
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Resolve version IDs and print upload metadata without uploading files",
    )
    args = parser.parse_args()

    token = os.environ.get("CURSEFORGE_TOKEN", "").strip()
    if not token:
        print("publish-curseforge: CURSEFORGE_TOKEN is not set", file=sys.stderr)
        return 1

    repo_root = Path(__file__).resolve().parent.parent
    dist_dir = Path(args.dist)
    changelog_path = Path(args.changelog)

    if not changelog_path.is_file():
        print(f"publish-curseforge: changelog not found: {changelog_path}", file=sys.stderr)
        return 1
    changelog = changelog_path.read_text(encoding="utf-8").strip()
    if not changelog:
        print(f"publish-curseforge: changelog is empty: {changelog_path}", file=sys.stderr)
        return 1

    fabric_jar = dist_dir / f"stonyperms-java-fabric-{args.version}.jar"
    neoforge_jar = dist_dir / f"stonyperms-java-neoforge-{args.version}.jar"
    if not args.dry_run:
        for jar in (fabric_jar, neoforge_jar):
            if not jar.is_file():
                print(f"publish-curseforge: missing release jar: {jar}", file=sys.stderr)
                return 1

    java_ver = extract_regex(
        repo_root / "core/build.gradle.kts",
        r"JavaVersion\.VERSION_([0-9]+)",
        "JAVA_VER",
    )
    fabric_mc_ver = extract_regex(
        repo_root / "fabric/build.gradle.kts",
        r'^\s*val\s+minecraftVersion\s*=\s*"([^"]+)"',
        "FABRIC_MC_VER",
    )
    neoforge_mc_ver = extract_regex(
        repo_root / "neoforge/build.gradle.kts",
        r'^\s*val\s+minecraftVersion\s*=\s*"([^"]+)"',
        "NEOFORGE_MC_VER",
    )

    version_types = api_get_json("/game/version-types", token)
    versions = api_get_json("/game/versions", token)

    modloader_type = resolve_type_id(version_types, "modloader", "Modloader", 68441)
    env_type = resolve_type_id(version_types, "environment", "Environment", 75208)
    java_type = resolve_type_id(version_types, "java", "Java", 2)

    fabric_id = resolve_version_id(versions, modloader_type, "Fabric")
    quilt_id = resolve_version_id(versions, modloader_type, "Quilt")
    neoforge_id = resolve_version_id(versions, modloader_type, "NeoForge")
    server_id = resolve_version_id(versions, env_type, "Server")
    java_id = resolve_version_id(versions, java_type, f"Java {java_ver}")
    fabric_mc_id = resolve_mc_mod_version_id(version_types, versions, fabric_mc_ver)
    neoforge_mc_id = resolve_mc_mod_version_id(version_types, versions, neoforge_mc_ver)

    release_type = determine_release_type(args.version)

    uploads = [
        (
            fabric_jar,
            {
                "changelog": changelog,
                "changelogType": "markdown",
                "displayName": f"StonyPerms v{args.version} (Fabric / Quilt {fabric_mc_ver})",
                "gameVersions": sorted({fabric_mc_id, fabric_id, quilt_id, server_id, java_id}),
                "releaseType": release_type,
                "relations": {
                    "projects": [
                        {"slug": "fabric-api", "type": "requiredDependency"},
                    ]
                },
            },
        ),
        (
            neoforge_jar,
            {
                "changelog": changelog,
                "changelogType": "markdown",
                "displayName": f"StonyPerms v{args.version} (NeoForge {neoforge_mc_ver})",
                "gameVersions": sorted({neoforge_mc_id, neoforge_id, server_id, java_id}),
                "releaseType": release_type,
            },
        ),
    ]

    print(
        f"Resolved CurseForge IDs: fabric_mc({fabric_mc_ver})={fabric_mc_id} "
        f"neoforge_mc({neoforge_mc_ver})={neoforge_mc_id} fabric={fabric_id} "
        f"quilt={quilt_id} neoforge={neoforge_id} server={server_id} java({java_ver})={java_id}"
    )

    if args.dry_run:
        for jar, meta in uploads:
            preview = dict(meta)
            preview["changelog"] = f"<{len(meta['changelog'])} chars>"
            print(f"[dry-run] {jar.name}: {json.dumps(preview)}")
        return 0

    for jar, meta in uploads:
        file_id = upload_file(args.project_id, meta, jar, token)
        print(f"Uploaded {jar.name} to CurseForge project {args.project_id} -> file id {file_id}")

    return 0


if __name__ == "__main__":
    sys.exit(main())

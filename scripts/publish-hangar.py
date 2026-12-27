#!/usr/bin/env python3
"""
publish-hangar.py - publish StonyPerms Paper/Folia and Velocity jars to Hangar
and optionally sync the project's main Markdown page.

Reads live Paper and Velocity version pins directly from Gradle build scripts,
verifies them against Hangar's live platform version catalog, uploads both jars
as one multi-platform Hangar release (PAPER + VELOCITY), and optionally updates
the project's main page from docs/storefront/hangar.md.

Requires HANGAR_API_KEY in the environment (never printed or logged).
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

API_BASE = "https://hangar.papermc.io/api/v1"
USER_AGENT = "stonyperms-release-publisher/1.0"


def redact(text: str, *secrets: str) -> str:
    out = text
    for secret in secrets:
        if secret:
            out = out.replace(secret, "[REDACTED]")
    return out


def extract_regex(path: Path, pattern: str, label: str) -> str:
    content = path.read_text(encoding="utf-8")
    match = re.search(pattern, content, re.MULTILINE)
    if not match:
        raise RuntimeError(f"failed to extract {label} from {path}")
    return match.group(1).strip()


def authenticate(api_key: str) -> str:
    url = f"{API_BASE}/authenticate?" + urllib.parse.urlencode({"apiKey": api_key})
    req = urllib.request.Request(
        url,
        data=b"",
        headers={
            "Accept": "application/json",
            "User-Agent": USER_AGENT,
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            payload = json.loads(resp.read().decode("utf-8"))
            token = str(payload.get("token", "")).strip()
            if not token:
                raise RuntimeError("Hangar /authenticate response missing token")
            return token
    except urllib.error.HTTPError as exc:
        body = redact(exc.read().decode("utf-8", errors="replace"), api_key)
        raise RuntimeError(f"POST /authenticate failed with HTTP {exc.code}: {body}") from None
    except urllib.error.URLError as exc:
        raise RuntimeError(f"POST /authenticate failed: {redact(str(exc), api_key)}") from None


def api_get_json(endpoint: str, jwt: str, api_key: str) -> object:
    req = urllib.request.Request(
        f"{API_BASE}{endpoint}",
        headers={
            "Authorization": f"HangarAuth {jwt}",
            "Accept": "application/json",
            "User-Agent": USER_AGENT,
        },
        method="GET",
    )
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        body = redact(exc.read().decode("utf-8", errors="replace"), api_key, jwt)
        raise RuntimeError(f"GET {endpoint} failed with HTTP {exc.code}: {body}") from None
    except urllib.error.URLError as exc:
        raise RuntimeError(f"GET {endpoint} failed: {redact(str(exc), api_key, jwt)}") from None


def flatten_platform_versions(entries: list[dict]) -> set[str]:
    known: set[str] = set()
    for entry in entries:
        ver = str(entry.get("version", "")).strip()
        if ver:
            known.add(ver)
        for sub in entry.get("subVersions") or []:
            s = str(sub).strip()
            if s:
                known.add(s)
    return known


def resolve_hangar_version(platform: str, raw_ver: str, jwt: str, api_key: str) -> str:
    entries = api_get_json(f"/platforms/{platform}/versions", jwt, api_key)
    if not isinstance(entries, list):
        raise RuntimeError(f"unexpected Hangar versions payload for {platform}")
    known = flatten_platform_versions(entries)
    if raw_ver in known:
        return raw_ver
    # Fallback to major.minor if Hangar tracks a minor line (e.g. 3.4 for 3.4.0-SNAPSHOT).
    parts = raw_ver.split(".")
    if len(parts) >= 2:
        minor = ".".join(parts[:2])
        if minor in known:
            return minor
    newest = [e.get("version") for e in entries[:8]]
    raise RuntimeError(
        f"Hangar platform {platform} does not list version '{raw_ver}' (newest lines: {newest})"
    )


def determine_channel(version: str) -> str:
    lower = version.lower()
    if "-alpha" in lower:
        return "Alpha"
    if "-" in lower:
        return "Snapshot"
    return "Release"


def encode_hangar_upload(version_upload: dict, files: list[Path]) -> tuple[bytes, str]:
    boundary = f"----stonyperms-hangar-{uuid.uuid4().hex}"
    meta_bytes = json.dumps(version_upload, ensure_ascii=False).encode("utf-8")

    parts = [
        f"--{boundary}\r\n".encode("ascii"),
        b'Content-Disposition: form-data; name="versionUpload"\r\n',
        b"Content-Type: application/json; charset=utf-8\r\n\r\n",
        meta_bytes,
        b"\r\n",
    ]
    for file_path in files:
        file_bytes = file_path.read_bytes()
        parts.extend(
            [
                f"--{boundary}\r\n".encode("ascii"),
                f'Content-Disposition: form-data; name="files"; filename="{file_path.name}"\r\n'.encode(
                    "utf-8"
                ),
                b"Content-Type: application/java-archive\r\n\r\n",
                file_bytes,
                b"\r\n",
            ]
        )
    parts.append(f"--{boundary}--\r\n".encode("ascii"))
    return b"".join(parts), f"multipart/form-data; boundary={boundary}"


def upload_version(
    project: str, version_upload: dict, files: list[Path], jwt: str, api_key: str
) -> dict:
    body, content_type = encode_hangar_upload(version_upload, files)
    endpoint = f"/projects/{project}/upload"
    req = urllib.request.Request(
        f"{API_BASE}{endpoint}",
        data=body,
        headers={
            "Authorization": f"HangarAuth {jwt}",
            "Content-Type": content_type,
            "Accept": "application/json",
            "User-Agent": USER_AGENT,
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=120) as resp:
            raw = resp.read().decode("utf-8").strip()
            return json.loads(raw) if raw else {}
    except urllib.error.HTTPError as exc:
        err_body = redact(exc.read().decode("utf-8", errors="replace"), api_key, jwt)
        raise RuntimeError(f"POST {endpoint} failed with HTTP {exc.code}: {err_body}") from None
    except urllib.error.URLError as exc:
        raise RuntimeError(f"POST {endpoint} failed: {redact(str(exc), api_key, jwt)}") from None


def update_main_page(project: str, content: str, jwt: str, api_key: str) -> None:
    endpoint = f"/pages/editmain/{project}"
    body = json.dumps({"content": content}, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        f"{API_BASE}{endpoint}",
        data=body,
        headers={
            "Authorization": f"HangarAuth {jwt}",
            "Content-Type": "application/json; charset=utf-8",
            "Accept": "application/json",
            "User-Agent": USER_AGENT,
        },
        method="PATCH",
    )
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            resp.read()
    except urllib.error.HTTPError as exc:
        err_body = redact(exc.read().decode("utf-8", errors="replace"), api_key, jwt)
        raise RuntimeError(f"PATCH {endpoint} failed with HTTP {exc.code}: {err_body}") from None
    except urllib.error.URLError as exc:
        raise RuntimeError(f"PATCH {endpoint} failed: {redact(str(exc), api_key, jwt)}") from None


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Upload StonyPerms Paper/Folia and Velocity jars to Hangar."
    )
    parser.add_argument("--project", required=True, help="Hangar project slug (e.g. StonyPerms)")
    parser.add_argument("--version", required=True, help="Release version without leading v (e.g. 0.5.8)")
    parser.add_argument(
        "--dist",
        default="",
        help="Directory containing release jars (required unless --external-base-url is set)",
    )
    parser.add_argument(
        "--external-base-url",
        default="",
        help="Base URL for externally hosted GitHub Release jars (e.g. https://github.com/owner/repo/releases/download/v0.5.8)",
    )
    parser.add_argument("--changelog", required=True, help="Path to Markdown changelog file")
    parser.add_argument(
        "--page",
        default="",
        help="Optional Markdown file to sync to the Hangar project's main page",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Validate auth and platform versions and print payload summary without mutating Hangar",
    )
    args = parser.parse_args()

    api_key = os.environ.get("HANGAR_API_KEY", "").strip()
    if not api_key:
        print("publish-hangar: HANGAR_API_KEY is not set", file=sys.stderr)
        return 1

    repo_root = Path(__file__).resolve().parent.parent
    changelog_path = Path(args.changelog)

    if not changelog_path.is_file():
        print(f"publish-hangar: changelog not found: {changelog_path}", file=sys.stderr)
        return 1
    changelog = changelog_path.read_text(encoding="utf-8").strip()
    if not changelog:
        print(f"publish-hangar: changelog is empty: {changelog_path}", file=sys.stderr)
        return 1

    page_content = ""
    if args.page:
        page_path = Path(args.page)
        if not page_path.is_file():
            print(f"publish-hangar: main page file not found: {page_path}", file=sys.stderr)
            return 1
        page_content = page_path.read_text(encoding="utf-8").strip()
        if not page_content:
            print(f"publish-hangar: main page file is empty: {page_path}", file=sys.stderr)
            return 1

    paper_filename = f"stonyperms-java-paper-{args.version}.jar"
    velocity_filename = f"stonyperms-java-velocity-{args.version}.jar"
    external_base = args.external_base_url.rstrip("/")

    upload_files: list[Path] = []
    if external_base:
        paper_external = f"{external_base}/{paper_filename}"
        velocity_external = f"{external_base}/{velocity_filename}"
    else:
        if not args.dist:
            print(
                "publish-hangar: --dist is required when --external-base-url is not set",
                file=sys.stderr,
            )
            return 2
        paper_jar = Path(args.dist) / paper_filename
        velocity_jar = Path(args.dist) / velocity_filename
        if not args.dry_run:
            for jar in (paper_jar, velocity_jar):
                if not jar.is_file():
                    print(f"publish-hangar: missing release jar: {jar}", file=sys.stderr)
                    return 1
        upload_files = [paper_jar, velocity_jar]
        paper_external = None
        velocity_external = None

    paper_api_ver = extract_regex(
        repo_root / "paper/build.gradle.kts",
        r'^\s*val\s+paperApiVersion\s*=\s*"([^"]+)"',
        "PAPER_API_VER",
    )
    paper_mc_match = re.match(r"^([0-9]+\.[0-9]+(?:\.[0-9]+)?)", paper_api_ver)
    if not paper_mc_match:
        raise RuntimeError(f"failed to derive PAPER_MC_VER from '{paper_api_ver}'")
    paper_mc_raw = paper_mc_match.group(1)

    velocity_api_ver = extract_regex(
        repo_root / "velocity/build.gradle.kts",
        r'^\s*val\s+velocityApiVersion\s*=\s*"([^"]+)"',
        "VELOCITY_API_VER",
    )
    velocity_ver_match = re.match(r"^([0-9]+\.[0-9]+(?:\.[0-9]+)?)", velocity_api_ver)
    if not velocity_ver_match:
        raise RuntimeError(f"failed to derive VELOCITY_VER from '{velocity_api_ver}'")
    velocity_raw = velocity_ver_match.group(1)

    jwt = authenticate(api_key)
    paper_ver = resolve_hangar_version("PAPER", paper_mc_raw, jwt, api_key)
    velocity_ver = resolve_hangar_version("VELOCITY", velocity_raw, jwt, api_key)

    channel = determine_channel(args.version)
    version_upload = {
        "version": args.version,
        "channel": channel,
        "description": changelog,
        "files": [
            {"platforms": ["PAPER"], "externalUrl": paper_external},
            {"platforms": ["VELOCITY"], "externalUrl": velocity_external},
        ],
        "platformDependencies": {
            "PAPER": [paper_ver],
            "VELOCITY": [velocity_ver],
        },
        "pluginDependencies": {
            "PAPER": [],
            "VELOCITY": [],
        },
    }

    print(
        f"Resolved Hangar targets for {args.project}: PAPER={paper_ver} VELOCITY={velocity_ver} "
        f"channel={channel}"
    )

    if args.dry_run:
        preview = dict(version_upload)
        preview["description"] = f"<{len(changelog)} chars>"
        print(f"[dry-run] files={[p.name for p in upload_files]} payload={json.dumps(preview)}")
        if page_content:
            print(f"[dry-run] would sync main page ({len(page_content)} chars)")
        return 0

    if page_content:
        update_main_page(args.project, page_content, jwt, api_key)
        print(f"Synced Hangar main page for {args.project} ({len(page_content)} chars)")

    result = upload_version(args.project, version_upload, upload_files, jwt, api_key)
    print(
        f"Published StonyPerms {args.version} (PAPER + VELOCITY) to Hangar project {args.project}: "
        f"{json.dumps(result)}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())

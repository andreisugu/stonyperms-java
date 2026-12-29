#!/usr/bin/env python3
"""
Headless Minecraft 26.4.1 (protocol 779) smoke-test client for stonyperms-java.

Connects as an offline-mode player over raw TCP (Handshake -> Login -> Configuration -> Play),
verifies real in-game packets delivered to the Minecraft client:
  - Tablist / scoreboard team prefix (`SetPlayerTeam` 0x6f or `PlayerInfoUpdate` 0x47)
  - Formatted chat broadcast (`SystemChat` 0x7c / `PlayerChat` 0x42 / `DisguisedChat` 0x21)
    in response to a real `ServerboundChatPacket` (0x09)
  - Non-OP player permission-gated command execution (`ServerboundChatCommandPacket` 0x07)
    including live `/stonyperms status` and `/stonyperms editor` URL delivery (and optional
    `open_url` click-event verification).

Zero external dependencies (Python 3 stdlib only).
"""

import argparse
import hashlib
import json
import os
import socket
import struct
import sys
import time
import urllib.request
import uuid
import zlib

PROTOCOL_VERSION = 779

# Login packets (MC 26.4.1)
SB_LOGIN_HELLO = 0x00
SB_LOGIN_ACK = 0x03
SB_LOGIN_OPTIONS_APPLIED = 0x05
CB_LOGIN_DISCONNECT = 0x00
CB_LOGIN_ENCRYPTION = 0x01
CB_LOGIN_SUCCESS = 0x02
CB_LOGIN_COMPRESSION = 0x03
CB_LOGIN_APPLY_OPTIONS = 0x06

# Configuration packets (MC 26.4.1)
SB_CFG_CLIENT_INFO = 0x00
SB_CFG_FINISH = 0x03
SB_CFG_KEEP_ALIVE = 0x04
SB_CFG_PONG = 0x05
SB_CFG_KNOWN_PACKS = 0x07
CB_CFG_DISCONNECT = 0x02
CB_CFG_FINISH = 0x03
CB_CFG_KEEP_ALIVE = 0x04
CB_CFG_PING = 0x05
CB_CFG_KNOWN_PACKS = 0x0F
CB_CFG_COMMANDS = 0x15

# Play packets (MC 26.4.1; note 0x00 clientbound is CLIENTBOUND_BUNDLE)
SB_PLAY_CHAT_COMMAND = 0x07
SB_PLAY_CHAT = 0x09
SB_PLAY_KEEP_ALIVE = 0x1C
SB_PLAY_PLAYER_LOADED = 0x2C
SB_PLAY_PONG = 0x2D

CB_PLAY_COMMANDS = 0x11
CB_PLAY_DISCONNECT = 0x21
CB_PLAY_DISGUISED_CHAT = 0x22
CB_PLAY_KEEP_ALIVE = 0x2E
CB_PLAY_LOGIN = 0x33
CB_PLAY_PING = 0x3F
CB_PLAY_PLAYER_CHAT = 0x43
CB_PLAY_PLAYER_INFO_UPDATE = 0x48
CB_PLAY_SET_PLAYER_TEAM = 0x70
CB_PLAY_SYSTEM_CHAT = 0x7D


def offline_uuid(username: str) -> uuid.UUID:
    digest = bytearray(hashlib.md5(f"OfflinePlayer:{username}".encode("utf-8")).digest())
    digest[6] = (digest[6] & 0x0F) | 0x30
    digest[8] = (digest[8] & 0x3F) | 0x80
    return uuid.UUID(bytes=bytes(digest))


def pack_varint(val: int) -> bytes:
    if val < 0:
        val &= 0xFFFFFFFF
    out = bytearray()
    while True:
        b = val & 0x7F
        val >>= 7
        if val:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def unpack_varint(data: bytes, offset: int = 0) -> tuple[int, int]:
    num = 0
    shift = 0
    while True:
        b = data[offset]
        offset += 1
        num |= (b & 0x7F) << shift
        if not (b & 0x80):
            if num >= (1 << 31):
                num -= 1 << 32
            return num, offset
        shift += 7
        if shift > 35:
            raise ValueError("VarInt too big")


def pack_string(s: str) -> bytes:
    raw = s.encode("utf-8")
    return pack_varint(len(raw)) + raw


def unpack_string(data: bytes, offset: int) -> tuple[str, int]:
    length, offset = unpack_varint(data, offset)
    end = offset + length
    if length < 0 or end > len(data):
        raise ValueError("String exceeds packet payload")
    return data[offset:end].decode("utf-8"), end


def extract_root_literals(payload: bytes) -> set[str]:
    """Decode direct root literal children from a BFS-encoded ClientboundCommandsPacket (0x11)."""
    if not payload:
        raise ValueError("Empty ClientboundCommandsPacket")
    _, off = unpack_varint(payload, 0)  # total node count
    root_flags = payload[off]
    off += 1
    if (root_flags & 0x03) != 0:
        raise ValueError(f"Expected root node at index 0, got flags=0x{root_flags:02x}")
    child_count, off = unpack_varint(payload, off)
    child_indices = []
    for _ in range(child_count):
        idx, off = unpack_varint(payload, off)
        child_indices.append(idx)
    if root_flags & 0x08:
        _, off = unpack_varint(payload, off)
    expected_indices = list(range(1, child_count + 1))
    if child_indices != expected_indices:
        raise ValueError(
            f"Root children are not contiguous BFS indices (got first 10={child_indices[:10]})"
        )
    roots: set[str] = set()
    for _ in range(child_count):
        flags = payload[off]
        off += 1
        if (flags & 0x03) != 1:
            raise ValueError(f"Expected literal child node under root, got flags=0x{flags:02x}")
        sub_count, off = unpack_varint(payload, off)
        for _ in range(sub_count):
            _, off = unpack_varint(payload, off)
        if flags & 0x08:
            _, off = unpack_varint(payload, off)
        name, off = unpack_string(payload, off)
        roots.add(name)
    return roots


def post_group_permission(hub_url: str, token: str, group: str, perm: str, value: bool) -> None:
    url = f"{hub_url.rstrip('/')}/v1/groups/{group}/permissions"
    body = json.dumps({"key": perm, "value": value}).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=body,
        headers={
            "Authorization": f"Bearer {token}",
            "Content-Type": "application/json",
        },
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=10) as resp:
        resp.read()


def recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError("Connection closed by server")
        buf.extend(chunk)
    return bytes(buf)


def recv_varint(sock: socket.socket) -> int:
    num = 0
    shift = 0
    while True:
        b = recv_exact(sock, 1)[0]
        num |= (b & 0x7F) << shift
        if not (b & 0x80):
            if num >= (1 << 31):
                num -= 1 << 32
            return num
        shift += 7
        if shift > 35:
            raise ValueError("VarInt too big")


def extract_printable(payload: bytes) -> str:
    """Extract readable ASCII/UTF-8 text runs from NBT/JSON text components."""
    out = []
    cur = bytearray()
    for b in payload:
        if 32 <= b <= 126:
            cur.append(b)
        else:
            if len(cur) >= 2:
                out.append(cur.decode("ascii", errors="ignore"))
            cur.clear()
    if len(cur) >= 2:
        out.append(cur.decode("ascii", errors="ignore"))
    return " ".join(out)


class McClient:
    def __init__(self, host: str, port: int, timeout: float = 20.0):
        self.host = host
        self.port = port
        self.sock = socket.create_connection((host, port), timeout=timeout)
        self.sock.settimeout(timeout)
        self.inbound_compression_threshold = -1
        self.outbound_compression_threshold = -1

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass

    def send_packet(self, packet_id: int, payload: bytes = b""):
        inner = pack_varint(packet_id) + payload
        if self.outbound_compression_threshold >= 0:
            if len(inner) >= self.outbound_compression_threshold:
                comp = zlib.compress(inner)
                body = pack_varint(len(inner)) + comp
            else:
                body = pack_varint(0) + inner
        else:
            body = inner
        self.sock.sendall(pack_varint(len(body)) + body)

    def recv_packet(self) -> tuple[int, bytes]:
        length = recv_varint(self.sock)
        body = recv_exact(self.sock, length)
        if self.inbound_compression_threshold >= 0:
            data_len, off = unpack_varint(body, 0)
            if data_len == 0:
                inner = body[off:]
            else:
                inner = zlib.decompress(body[off:])
        else:
            inner = body
        pid, off = unpack_varint(inner, 0)
        return pid, inner[off:]


def run_bot(args) -> int:
    player_uuid = offline_uuid(args.username)
    print(f"[mc-bot] Connecting to {args.host}:{args.port} as {args.username} ({player_uuid}) [proto {PROTOCOL_VERSION}]")
    client = McClient(args.host, args.port, timeout=args.timeout)
    try:
        # 1. Handshake (intent 2 = login)
        hs = (
            pack_varint(PROTOCOL_VERSION)
            + pack_string(args.host)
            + struct.pack(">H", args.port)
            + pack_varint(2)
        )
        client.send_packet(0x00, hs)

        # 2. Login Hello
        client.send_packet(SB_LOGIN_HELLO, pack_string(args.username) + player_uuid.bytes)

        # Login loop (MC 26.4.1 uses staged ConnectionOptionsPacket flags:
        # CB_LOGIN_COMPRESSION sets the pending threshold; compression actually
        # activates when CB_LOGIN_APPLY_OPTIONS or CB_LOGIN_SUCCESS sets FLAG_COMPRESSION=2.)
        pending_compression = -1
        while True:
            pid, payload = client.recv_packet()
            if pid == CB_LOGIN_DISCONNECT:
                raise RuntimeError(f"Login disconnect: {extract_printable(payload)}")
            elif pid == CB_LOGIN_ENCRYPTION:
                raise RuntimeError("Server requested online-mode encryption (expected online-mode=false)")
            elif pid == CB_LOGIN_COMPRESSION:
                pending_compression, _ = unpack_varint(payload, 0)
            elif pid == CB_LOGIN_APPLY_OPTIONS:
                opts = payload[0] if payload else 0
                if (opts & 2) != 0 and pending_compression >= 0:
                    client.inbound_compression_threshold = pending_compression
                client.send_packet(SB_LOGIN_OPTIONS_APPLIED, b"")
                if (opts & 2) != 0 and pending_compression >= 0:
                    client.outbound_compression_threshold = pending_compression
            elif pid == CB_LOGIN_SUCCESS:
                opts = payload[-1] if payload else 0
                if (opts & 2) != 0 and pending_compression >= 0:
                    client.inbound_compression_threshold = pending_compression
                client.send_packet(SB_LOGIN_ACK, b"")
                if (opts & 2) != 0 and pending_compression >= 0:
                    client.outbound_compression_threshold = pending_compression
                break

        # 3. Configuration loop
        # Send basic client information (locale, viewDist, chatMode=0, chatColors=true, skin=0x7f, mainHand=1, textFilter=false, allowListing=true, particles=0)
        cfg_info = (
            pack_string("en_us")
            + struct.pack(">b", 2)
            + pack_varint(0)
            + b"\x01"
            + struct.pack(">B", 0x7F)
            + pack_varint(1)
            + b"\x00\x01"
            + pack_varint(0)
        )
        client.send_packet(SB_CFG_CLIENT_INFO, cfg_info)

        saw_commands = False
        while True:
            pid, payload = client.recv_packet()
            if pid == CB_CFG_DISCONNECT:
                raise RuntimeError(f"Config disconnect: {extract_printable(payload)}")
            elif pid == CB_CFG_KEEP_ALIVE:
                client.send_packet(SB_CFG_KEEP_ALIVE, payload)
            elif pid == CB_CFG_PING:
                client.send_packet(SB_CFG_PONG, payload)
            elif pid == CB_CFG_KNOWN_PACKS:
                client.send_packet(SB_CFG_KNOWN_PACKS, pack_varint(0))
            elif pid == CB_CFG_COMMANDS:
                saw_commands = True
            elif pid == CB_CFG_FINISH:
                client.send_packet(SB_CFG_FINISH, b"")
                break

        # 4. Play loop
        joined = False
        saw_prefix_display = False
        saw_chat_formatted = False
        saw_command_reply = False
        saw_click_url = False
        play_cmd_packets: list[bytes] = []

        sent_chat = False
        sent_cmd = False
        join_at = 0.0
        chat_sent_at = 0.0
        deadline = time.monotonic() + args.timeout

        need_play_cmds = bool(
            args.expect_root_cmd or args.expect_absent_root_cmd or args.toggle_hub_url
        )

        client.sock.settimeout(0.5)
        while time.monotonic() < deadline:
            now = time.monotonic()
            if joined and not sent_chat and (now - join_at) >= 2.0:
                print(f"[mc-bot] Sending chat: {args.chat_text}", flush=True)
                chat_payload = (
                    pack_string(args.chat_text)
                    + struct.pack(">q", int(time.time() * 1000))
                    + struct.pack(">q", 0)
                    + b"\x00"            # Optional<MessageSignature> empty
                    + pack_varint(0)     # LastSeenMessages.Update.offset
                    + b"\x00\x00\x00"    # fixedBitSet(20) = 3 bytes
                    + b"\x00"            # checksum = IGNORE_CHECKSUM
                )
                client.send_packet(SB_PLAY_CHAT, chat_payload)
                sent_chat = True
                chat_sent_at = now

            if joined and sent_chat and not sent_cmd and args.command and (now - chat_sent_at) >= 1.5:
                print(f"[mc-bot] Sending player command: /{args.command}", flush=True)
                client.send_packet(SB_PLAY_CHAT_COMMAND, pack_string(args.command))
                sent_cmd = True

            # Check early success
            if (
                joined
                and saw_commands
                and (not need_play_cmds or play_cmd_packets)
                and (not args.expect_prefix or saw_prefix_display)
                and (not args.expect_chat or saw_chat_formatted)
                and (not args.expect_command_reply or saw_command_reply)
                and (not args.expect_click_url or saw_click_url)
            ):
                if need_play_cmds:
                    initial_roots = extract_root_literals(play_cmd_packets[-1])
                    missing = [c for c in args.expect_root_cmd if c not in initial_roots]
                    unexpected = [c for c in args.expect_absent_root_cmd if c in initial_roots]
                    if missing or unexpected:
                        raise RuntimeError(
                            f"Initial 0x11 root mismatch: missing={missing} unexpected={unexpected} "
                            f"root_count={len(initial_roots)}"
                        )
                    print(
                        f"[mc-bot] Verified initial 0x11 roots ({len(initial_roots)} total): "
                        f"present={args.expect_root_cmd} absent={args.expect_absent_root_cmd}",
                        flush=True,
                    )

                if args.toggle_hub_url:
                    token = os.environ.get("STONYPERMS_TOGGLE_TOKEN", "")
                    if not token or not args.toggle_perm:
                        raise RuntimeError("toggle requires STONYPERMS_TOGGLE_TOKEN env and --toggle-perm")

                    def wait_cmd_push(start_count: int, timeout_s: float = 8.0) -> list[bytes]:
                        wait_end = time.monotonic() + timeout_s
                        last_seen: float | None = None
                        seen = start_count
                        while time.monotonic() < wait_end:
                            if last_seen is not None and (time.monotonic() - last_seen) >= 1.2:
                                break
                            try:
                                pid, payload = client.recv_packet()
                            except socket.timeout:
                                continue
                            if pid == CB_PLAY_DISCONNECT:
                                raise RuntimeError(f"Play disconnect: {extract_printable(payload)}")
                            elif pid == CB_PLAY_KEEP_ALIVE:
                                client.send_packet(SB_PLAY_KEEP_ALIVE, payload)
                            elif pid == CB_PLAY_PING:
                                client.send_packet(SB_PLAY_PONG, payload)
                            elif pid == CB_PLAY_COMMANDS:
                                play_cmd_packets.append(payload)
                                seen = len(play_cmd_packets)
                                last_seen = time.monotonic()
                        return play_cmd_packets[start_count:]

                    n0 = len(play_cmd_packets)
                    post_group_permission(
                        args.toggle_hub_url, token, args.toggle_group, args.toggle_perm, True
                    )
                    grant_pkts = wait_cmd_push(n0)
                    if not grant_pkts:
                        raise RuntimeError(
                            f"No mid-session 0x11 packet pushed after granting {args.toggle_perm}"
                        )
                    if args.expect_toggle_root:
                        grant_roots = extract_root_literals(grant_pkts[-1])
                        if args.expect_toggle_root not in grant_roots:
                            raise RuntimeError(
                                f"Expected '{args.expect_toggle_root}' in pushed 0x11 after granting "
                                f"{args.toggle_perm} (got {len(grant_roots)} roots)"
                            )

                    n1 = len(play_cmd_packets)
                    post_group_permission(
                        args.toggle_hub_url, token, args.toggle_group, args.toggle_perm, False
                    )
                    deny_pkts = wait_cmd_push(n1)
                    if not deny_pkts:
                        raise RuntimeError(
                            f"No mid-session 0x11 packet pushed after denying {args.toggle_perm}"
                        )
                    if args.expect_toggle_root:
                        deny_roots = extract_root_literals(deny_pkts[-1])
                        if args.expect_toggle_root in deny_roots:
                            raise RuntimeError(
                                f"Expected '{args.expect_toggle_root}' removed from pushed 0x11 after denying "
                                f"{args.toggle_perm}"
                            )
                    print(
                        f"[mc-bot] PASS live 0x11 push: perm={args.toggle_perm} "
                        f"root={args.expect_toggle_root or '<push-only>'} "
                        f"grant_pushes={len(grant_pkts)} deny_pushes={len(deny_pkts)}",
                        flush=True,
                    )

                print(
                    f"[mc-bot] PASS: joined={joined} commands={saw_commands} "
                    f"prefix_display={saw_prefix_display} formatted_chat={saw_chat_formatted} "
                    f"cmd_reply={saw_command_reply} click_url={saw_click_url}",
                    flush=True,
                )
                return 0

            try:
                pid, payload = client.recv_packet()
            except socket.timeout:
                continue

            if pid == CB_PLAY_DISCONNECT:
                raise RuntimeError(f"Play disconnect: {extract_printable(payload)}")
            elif pid == CB_PLAY_KEEP_ALIVE:
                client.send_packet(SB_PLAY_KEEP_ALIVE, payload)
            elif pid == CB_PLAY_PING:
                client.send_packet(SB_PLAY_PONG, payload)
            elif pid == CB_PLAY_LOGIN:
                joined = True
                join_at = time.monotonic()
                client.send_packet(SB_PLAY_PLAYER_LOADED, b"")
                print("[mc-bot] Entered PLAY state", flush=True)
            elif pid == CB_PLAY_COMMANDS:
                saw_commands = True
                play_cmd_packets.append(payload)
            elif pid in (CB_PLAY_SET_PLAYER_TEAM, CB_PLAY_PLAYER_INFO_UPDATE):
                txt = extract_printable(payload)
                if args.expect_prefix and args.expect_prefix in txt:
                    if not saw_prefix_display:
                        print(f"[mc-bot] Observed prefix '{args.expect_prefix}' in packet 0x{pid:02x}", flush=True)
                    saw_prefix_display = True
            elif pid in (CB_PLAY_SYSTEM_CHAT, CB_PLAY_PLAYER_CHAT, CB_PLAY_DISGUISED_CHAT):
                txt = extract_printable(payload)
                if args.verbose:
                    print(f"[mc-bot] chat(0x{pid:02x}): {txt}", flush=True)
                if (
                    args.expect_chat
                    and args.expect_chat in txt
                    and args.chat_text in txt
                    and args.username in txt
                ):
                    if not saw_chat_formatted:
                        print(f"[mc-bot] Observed formatted chat in packet 0x{pid:02x}: {txt}", flush=True)
                    saw_chat_formatted = True
                if args.expect_command_reply and args.expect_command_reply in txt:
                    if not saw_command_reply:
                        print(f"[mc-bot] Observed command reply '{args.expect_command_reply}': {txt}", flush=True)
                    saw_command_reply = True
                if args.expect_click_url and "open_url" in txt and args.expect_command_reply in txt:
                    if not saw_click_url:
                        print(f"[mc-bot] Observed clickable open_url component: {txt}", flush=True)
                    saw_click_url = True

        raise RuntimeError(
            f"Timed out waiting for assertions: joined={joined} commands={saw_commands} "
            f"prefix_display={saw_prefix_display} formatted_chat={saw_chat_formatted} "
            f"cmd_reply={saw_command_reply} click_url={saw_click_url}"
        )
    finally:
        client.close()


def main() -> int:
    p = argparse.ArgumentParser(description="Headless MC 26.4.1 smoke test bot")
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, required=True)
    p.add_argument("--username", default="SmokePlayer")
    p.add_argument("--timeout", type=float, default=25.0)
    p.add_argument("--chat-text", default="hello from live bot!")
    p.add_argument("--expect-prefix", default="[VIP]")
    p.add_argument("--expect-chat", default="[VIP]")
    p.add_argument("--command", default="stonyperms editor")
    p.add_argument("--expect-command-reply", default="/editor?session=")
    p.add_argument("--expect-click-url", action="store_true")
    p.add_argument("--expect-root-cmd", action="append", default=[])
    p.add_argument("--expect-absent-root-cmd", action="append", default=[])
    p.add_argument("--toggle-hub-url", default="")
    p.add_argument("--toggle-group", default="vip")
    p.add_argument("--toggle-perm", default="")
    p.add_argument("--expect-toggle-root", default="")
    p.add_argument("--verbose", action="store_true")
    args = p.parse_args()
    try:
        return run_bot(args)
    except Exception as exc:
        print(f"[mc-bot] FAIL: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())

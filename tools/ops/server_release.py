#!/usr/bin/env python3
"""Versioned game-server releases with activate/rollback. Author: Peppone Choi.

A release is a copy of ``server/app/build/install/app`` (Gradle installDist) under
``RELEASES/<name>`` with a SHA-256 manifest. ``CURRENT``/``PREVIOUS`` text files name the
active and the prior release; start scripts read ``classpath`` instead of the build tree.
Switching is refused while the ops ``/health`` endpoint answers, and a release whose files
no longer match its manifest is never activated.

    server_release.py install  BUILD_DIR --releases DIR --name NAME
    server_release.py activate NAME --releases DIR --backup ARCHIVE [--backup ARCHIVE ...]
    server_release.py rollback --releases DIR

A new release may write formats the old one cannot read, so ``activate`` needs a backup made by
``state_backup.py backup`` after the server stopped (one per world). It is refused when the backup is damaged
or differs from the files on disk. ``--definitions-db`` also needs the server's live backup; only its database part
is used, because its files are older than the saved state. The stores named by the backup also go through the format checks below and are
remembered in ``SWITCH.json``, so ``rollback`` checks the same stores without listing them again. A server that
saves nothing uses ``--no-saved-state`` instead. With ``--definitions-db`` one archive must hold the definitions
database (the server's live backup does).

With ``--characters`` (the live ``LOGH7_CHARACTERS_FILE``) a switch is refused when the saved state
uses a record format the target release cannot read. An older release still starts and answers
``/health`` with such state; it fails only when the character store is first opened (a login), so
the operator must restore the pre-upgrade backup first. ``--world`` (``LOGH7_WORLD_STATE_DIR``) adds
the versioned store headers (``LOGH7-STOCK-N``, ``LOGH7-NAV-N``, ``LOGH7-WORLD-N``): each must be an
exact string constant of the matching store class in the target release. ``--definitions-db``
(full definitions published in PostgreSQL, not only colors) requires the PostgreSQL country definition reader.
``--world-definition`` (``LOGH7_WORLD_FILE``) requires a reader for its ``schema=`` (2: country starts).
``--session`` checks checkpoint/journal framing and schema (repeat for every session directory).
``--accounts`` and ``--account-fame`` check the stored login and shared-fame formats.
    server_release.py classpath --releases DIR
"""
from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import shutil
import struct
import sys
import time
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from state_backup import (DEFAULT_HEALTH, DEFINITIONS, RUN_LINES, created_at, definitions_lines, has_characters,  # noqa: E402
                          load, server_running, sha256, state_files, tool_line)

MANIFEST = "release.json"
# What the last activation left behind: the release it came from, its backups and the checked state paths.
SWITCH = "SWITCH.json"
# A database backup older than this may miss published definitions, so the operator has to accept it.
DEFINITIONS_MAX_AGE_SECONDS = 3600
FORMAT = "LOGH7-SERVER-RELEASE-1"
# Country definitions in PostgreSQL (LOGH7_DEFINITIONS_JDBC_URL): a release without this reader starts
# on its built-in catalog and silently ignores the published definitions.
DEFINITIONS_READER = "org/logh7/persistence/PostgresCountryDefinitions.class"
# Saved-record formats and the class a release needs to read them (PR #290: character profile v2).
RECORD_FORMATS = (("character profile v2", "v2:", "org/logh7/gateway/CharacterProfile.class"),)
SESSION_CODEC = "org/logh7/persistence/SessionCodec.class"
# First session schema whose checkpoint names a later journal segment as its base.
SEGMENTED_SESSION_SCHEMA = 4
ACCOUNT_PASSWORD = "org/logh7/gateway/AccountPassword.class"
FILE_ACCOUNTS = "org/logh7/gateway/FileAccounts.class"
ACCOUNT_SANCTIONS = "org/logh7/gateway/AccountSanctions.class"
FAME_STORAGE = "org/logh7/gateway/FameLedger$Storage.class"


# Versioned state files: the first tab-separated header field (e.g. ``LOGH7-STOCK-42``) must be a
# string constant of the store class in the target release, or that release rejects the file.
HEADER_READERS = (("LOGH7-STOCK-", "org/logh7/persistence/FilePlanetStockStore.class"),
                  ("LOGH7-NAV-", "org/logh7/persistence/FileNavigationStore.class"),
                  ("LOGH7-WORLD-", "org/logh7/persistence/FileWorldStateStore.class"))
# Stock and navigation file limit of the releases whose store classes have no MAX_BYTES constant.
OLD_STORE_BYTES = 4_000_000


# World definition (LOGH7_WORLD_FILE) ``schema=N``: schema 1 is read by every release; a later schema
# needs a release whose reader holds the listed exact string constant (codex/live-country-identity).
WORLD_SCHEMAS = {
    "2": ("org/logh7/engine/Galaxy$Companion.class", "Country starts require world schema 2"),
    "3": ("org/logh7/engine/Galaxy$Companion.class", "Initial owners require world schema 3"),
    "4": ("org/logh7/engine/Galaxy$Companion.class", "Unaffiliated starts require world schema 4"),
}
SCHEMA_READERS_CLASSES = {reader for reader, _ in WORLD_SCHEMAS.values()}


def java_properties(text: str) -> dict[str, str]:
    """java.util.Properties.load semantics (Galaxy.load): ``=``, ``:`` or whitespace separators,
    ``#``/``!`` comments, backslash line continuation and escapes, and the last duplicate wins."""
    logical, pending = [], ""
    for raw in text.splitlines():
        line = (pending + raw.lstrip()) if pending else raw.lstrip()
        if not pending and (not line or line[0] in "#!"):
            continue
        trailing = len(line) - len(line.rstrip("\\"))
        if trailing % 2 == 1:
            pending = line[:-1]
            continue
        pending = ""
        logical.append(line)
    if pending:
        logical.append(pending)

    def unescape(value: str) -> str:
        out, i = [], 0
        while i < len(value):
            ch = value[i]
            if ch == "\\" and i + 1 < len(value):
                nxt = value[i + 1]
                if nxt == "u" and i + 5 < len(value):
                    out.append(chr(int(value[i + 2:i + 6], 16)))
                    i += 6
                    continue
                out.append({"t": "\t", "n": "\n", "r": "\r", "f": "\f"}.get(nxt, nxt))
                i += 2
                continue
            out.append(ch)
            i += 1
        return "".join(out)

    result: dict[str, str] = {}
    for line in logical:
        i, end = 0, len(line)
        while i < end:
            if line[i] == "\\":
                i += 2
                continue
            if line[i] in "=: \t\f":
                break
            i += 1
        key = line[:min(i, end)]
        j = i
        while j < end and line[j] in " \t\f":
            j += 1
        if j < end and line[j] in "=:":
            j += 1
            while j < end and line[j] in " \t\f":
                j += 1
        result[unescape(key)] = unescape(line[j:])
    return result


def unreadable_world_definition(classes: dict[str, bytes], definition: Path | None) -> list[str]:
    if definition is None:
        return []
    schema = java_properties(definition.read_text(encoding="utf-8", errors="replace")).get("schema")
    if schema is None:
        return [f"no world schema in {definition.name}"]
    if schema == "1":
        return []
    reader = WORLD_SCHEMAS.get(schema)
    if reader is None:
        return [f"unknown world schema {schema} in {definition.name}"]
    if not has_constant(classes.get(reader[0], b""), reader[1]):
        return [f"world schema {schema} in {definition.name}"]
    return []


def release_classes(root: Path) -> dict[str, bytes]:
    classes: dict[str, bytes] = {}
    readers = ({DEFINITIONS_READER, SESSION_CODEC, ACCOUNT_PASSWORD, FILE_ACCOUNTS, ACCOUNT_SANCTIONS, FAME_STORAGE,
                "org/logh7/persistence/FileCommunicationStore.class"} | SCHEMA_READERS_CLASSES |
               {reader for _, reader in HEADER_READERS} | {reader for _, _, reader in RECORD_FORMATS})
    for jar in (root / "lib").glob("*.jar"):
        try:
            with zipfile.ZipFile(jar) as archive:
                for name in readers.intersection(archive.namelist()):
                    classes[name] = archive.read(name)
        except zipfile.BadZipFile:
            continue
    return classes


def has_constant(code: bytes, text: str) -> bool:
    """True when the class file holds ``text`` as an exact CONSTANT_Utf8 entry (not a prefix)."""
    data = text.encode("utf-8")
    return b"\x01" + len(data).to_bytes(2, "big") + data in code


def int_constant(code: bytes, field: str) -> int:
    """Read a static int field's JVM ConstantValue (0 if absent) without starting the target release."""
    stream = io.BytesIO(code)

    def u2():
        return struct.unpack(">H", stream.read(2))[0]

    def u4():
        return struct.unpack(">I", stream.read(4))[0]

    if stream.read(4) != b"\xca\xfe\xba\xbe":
        return 0
    stream.read(4)
    constants: dict[int, bytes | int] = {}
    index = 1
    try:
        count = u2()
        sizes = {4: 4, 5: 8, 6: 8, 7: 2, 8: 2, 9: 4, 10: 4, 11: 4, 12: 4,
                 15: 3, 16: 2, 17: 4, 18: 4, 19: 2, 20: 2}
        while index < count:
            tag = stream.read(1)[0]
            if tag == 1:
                constants[index] = stream.read(u2())
            elif tag == 3:
                constants[index] = u4()
            else:
                stream.seek(sizes[tag], io.SEEK_CUR)
            index += 2 if tag in (5, 6) else 1
        stream.read(6)  # access flags, this class, super class
        stream.seek(2 * u2(), io.SEEK_CUR)  # interfaces
        for _ in range(u2()):
            stream.read(2)  # access flags
            name, descriptor = constants[u2()], constants[u2()]
            for _ in range(u2()):
                attribute, length = constants[u2()], u4()
                if name == field.encode() and descriptor == b"I" and attribute == b"ConstantValue" and length == 2:
                    value = constants[u2()]
                    return value if isinstance(value, int) else 0
                stream.seek(length, io.SEEK_CUR)
    except (IndexError, KeyError, struct.error):
        return 0
    return 0


def session_problems(classes: dict[str, bytes], sessions: list[Path]) -> list[str]:
    if not sessions:
        return []
    limit = int_constant(classes.get(SESSION_CODEC, b""), "SCHEMA")
    problems = []
    for directory in sessions:
        if not directory.is_dir():
            problems.append(f"session directory not found: {directory}")
            continue
        checkpoint, previous = directory / "session.checkpoint", directory / "session.checkpoint.previous"
        if not checkpoint.is_file():
            problems.append(f"session checkpoint missing: {directory}")
            continue
        # A fresh checkpoint can exist before the journal is created. Later segments are named session.journal.<seq>;
        # a release that knows only the first one would append there and hide the newer records.
        segments = sorted(directory.glob("session.journal*"))
        if limit < SEGMENTED_SESSION_SCHEMA and any(path.name != "session.journal" for path in segments):
            problems.append(f"session journal segments need session schema {SEGMENTED_SESSION_SCHEMA}: {directory}")
        for path in (checkpoint, *([previous] if previous.exists() else []), *segments):
            single = path in (checkpoint, previous)
            # Releases that read segments also allow a checkpoint its two states.
            frame_limit = (16 if single and limit >= SEGMENTED_SESSION_SCHEMA else 8) * 1024 * 1024
            try:
                with path.open("rb") as stream:
                    frames = 0
                    for header in iter(lambda: stream.read(4), b""):
                        size = int.from_bytes(header, "big")
                        if len(header) != 4 or not 4 <= size <= frame_limit:
                            raise ValueError("invalid session frame length")
                        payload, checksum = stream.read(size), stream.read(32)
                        if len(payload) != size or hashlib.sha256(payload).digest() != checksum:
                            raise ValueError("invalid session frame checksum")
                        schema = int.from_bytes(payload[:4], "big")
                        if not 1 <= schema <= limit:
                            raise ValueError(f"unsupported session schema {schema}")
                        frames += 1
                        if single and frames > 1:
                            break
                    if single and frames != 1:
                        raise ValueError("invalid session checkpoint frame count")
            except (ValueError, OSError) as error:
                problems.append(f"{error} in {path}")
    return problems


def player_state_problems(classes: dict[str, bytes], accounts: Path | None, account_fame: Path | None) -> list[str]:
    problems = []
    for path in (accounts, account_fame):
        if path is None:
            continue
        try:
            values = java_properties(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            problems.append(f"unreadable player state file: {path}")
            continue
        if path == accounts:
            if (any(value.startswith("pbkdf2-sha256:") for value in values.values()) and
                    not has_constant(classes.get(ACCOUNT_PASSWORD, b""), "pbkdf2-sha256")):
                problems.append(f"hashed account passwords in {path.name}")
            if ("pbkdf2-sha256:removed" in values.values() and
                    not has_constant(classes.get(FILE_ACCOUNTS, b""), "pbkdf2-sha256:removed")):
                problems.append(f"reserved account names in {path.name}")
            if (any(value.startswith("pbkdf2-sha256:") and ":recovery-v1:" in value for value in values.values()) and
                    not has_constant(classes.get(FILE_ACCOUNTS, b""), ":recovery-v1:")):
                problems.append(f"account recovery codes in {path.name}")
            # A release without this reader would let every suspended or muted account back in.
            sanctions = path.with_name(path.name + ".sanctions")
            if sanctions.is_file() and ACCOUNT_SANCTIONS not in classes:
                try:
                    text = sanctions.read_text(encoding="utf-8")
                    entries = java_properties(text)
                    # The same damage that stops the server (AccountSanctions.load) must not read as "none running".
                    if not text.endswith("\n") or int(entries.pop("@count")) != len(entries):
                        raise ValueError("damaged sanctions")
                    ends = [int(end) for end in entries.values()]
                except (OSError, ValueError, KeyError):
                    problems.append(f"unreadable player state file: {sanctions}")
                else:
                    if any(end > time.time() * 1000 for end in ends):
                        problems.append(f"running account sanctions in {sanctions.name}")
        else:
            format_name = "LOGH7-ACCOUNT-FAME-1"
            if values.get("@format") != format_name or not has_constant(classes.get(FAME_STORAGE, b""), format_name):
                problems.append(f"unsupported shared account fame format in {path.name}")
    return problems


def unreadable_headers(classes: dict[str, bytes], world: Path | None, characters: Path | None) -> list[str]:
    files: list[Path] = []
    if world is not None and (world / "CURRENT").is_file():
        # FileWorldStateStore loads only the slot named by CURRENT; an inactive slot left by a failed
        # update is overwritten by the next save and must not block the rollback.
        files.append(world / "CURRENT")
        fields = (world / "CURRENT").read_text(encoding="latin-1").strip().split("\t")
        if len(fields) == 3 and fields[1] in ("0", "1"):
            slot = world / f"slot-{fields[1]}"
            files += [p for p in slot.glob("*.tsv") if p.is_file()]
    if characters is not None:
        files += [characters.with_name(characters.name + suffix) for suffix in (".navigation", ".planet-stocks")]
    missing = []
    for path in files:
        if not path.is_file():
            continue
        with path.open("rb") as stream:
            head = stream.readline(256).decode("latin-1").split("\t", 1)[0].strip()
        for prefix, reader in HEADER_READERS:
            if head.startswith(prefix) and not has_constant(classes.get(reader, b""), head):
                missing.append(f"{head} in {path.name}")
            # Releases before the constant refuse a larger file at start and when saving.
            size_limit = int_constant(classes.get(reader, b""), "MAX_BYTES") or OLD_STORE_BYTES
            if head.startswith(prefix) and path.stat().st_size > size_limit:
                missing.append(f"{path.stat().st_size} bytes in {path.name} (the target reads {size_limit})")
    return missing


def unreadable(classes: dict[str, bytes], characters: Path | None, world: Path | None = None) -> list[str]:
    """Character and world formats that the target release has no reader for."""
    missing = unreadable_headers(classes, world, characters)
    if characters is None:
        return missing
    # Mail format 4 stores actual country IDs (0 is unattached), not native display codes.
    # Every saved generation is addressable, so an older reader must not be activated over it.
    reader = classes.get("org/logh7/persistence/FileCommunicationStore.class", b"")
    for mail in characters.parent.glob(f"{characters.name}.mail.session-*"):
        if not mail.is_file() or not mail.name.rsplit("-", 1)[1].isdigit():
            continue
        with mail.open("rb") as stream:
            header = stream.read(4)
        if header == bytes.fromhex("4c374d34") and b"\x03" + header not in reader:
            missing.append(f"mail country format 4 in {mail.name}")
    # Generation 1 uses the file itself; later session generations use `<file>.session-<n>`
    # (CharacterStores.path). Every generation on disk may be loaded, so check them all.
    stores = [characters] + [p for p in characters.parent.glob(f"{characters.name}.session-*")
                             if p.name.rsplit("-", 1)[1].isdigit()]
    values = []
    for store in stores:
        if not store.is_file():
            continue
        values.extend(java_properties(store.read_text(encoding="utf-8")).values())
    return missing + [name for name, prefix, reader in RECORD_FORMATS
                      if reader not in classes and any(value.startswith(prefix) for value in values)]


def pointer(releases: Path, name: str) -> str | None:
    path = releases / name
    return path.read_text(encoding="utf-8").strip() if path.is_file() else None


def checked(releases: Path, name: str) -> Path:
    root = releases / name
    if not (root / MANIFEST).is_file():
        raise SystemExit(f"release not installed: {root}")
    manifest = json.loads((root / MANIFEST).read_text(encoding="utf-8"))
    if manifest.get("format") != FORMAT or manifest.get("name") != name:
        raise SystemExit(f"not a release: {root}")
    bad = [f["path"] for f in manifest["files"] if not (root / f["path"]).is_file() or sha256(root / f["path"]) != f["sha256"]]
    if bad:
        raise SystemExit(f"release {name} damaged: " + ", ".join(bad))
    if not (root / "lib").is_dir():
        raise SystemExit(f"release {name} has no lib directory")
    return root


def install(args: argparse.Namespace) -> None:
    source, releases = Path(args.build), Path(args.releases)
    if not (source / "lib").is_dir():
        raise SystemExit(f"not an installDist tree: {source}")
    plain = args.name.rstrip(" .").upper()
    if "/" in args.name or "\\" in args.name or plain in ("", "CURRENT", "PREVIOUS", SWITCH.upper()) or plain.endswith(".PARTIAL"):
        raise SystemExit(f"bad release name: {args.name}")
    target = releases / args.name
    if target.exists():
        raise SystemExit(f"release already exists: {target}")
    # An interrupted copy never looks installed and does not block the next try.
    partial = releases / f"{args.name}.partial"
    shutil.rmtree(partial, ignore_errors=True)
    shutil.copytree(source, partial)
    files = [{"path": p.relative_to(partial).as_posix(), "sha256": sha256(p)} for p in sorted(partial.rglob("*")) if p.is_file()]
    (partial / MANIFEST).write_text(json.dumps({"format": FORMAT, "name": args.name, "files": files}, indent=1) + "\n", encoding="utf-8")
    partial.rename(target)
    print(f"installed {args.name}: {len(files)} files")


def write_file(path: Path, text: str) -> None:
    """Replace the file in one step: an interrupted switch leaves the old pointer, not an empty one."""
    partial = path.with_name(path.name + ".partial")
    with partial.open("w", encoding="utf-8", newline="\n") as stream:
        stream.write(text)
        stream.flush()
        os.fsync(stream.fileno())
    partial.replace(path)


def backed_up_state(archives: list[Path]) -> tuple[dict[str, list[Path]], list[Path], list[tuple[tuple[int, int], Path]]]:
    """(state paths whose backup equals the files on disk, those backups, [(time, backup)] with the definitions DB)."""
    covered: dict[str, list[Path]] = {"characters": [], "world": [], "session": [], "accounts": []}
    current: list[Path] = []
    databases: list[tuple[tuple[int, int], Path]] = []
    older: list[tuple[Path, dict[str, Path], list[str]]] = []
    for archive in archives:
        manifest = load(archive)
        if any(entry["group"] == DEFINITIONS for entry in manifest["files"]):
            databases.append((created_at(manifest), archive))
        roots = {group: Path(root) for group, root in manifest["roots"].items()}
        paths = {"characters": roots["characters"] / manifest["characters"], "world": roots["world"], "session": roots["session"]}
        if "accounts" in manifest:
            paths["accounts"] = roots["accounts"] / manifest["accounts"]
        live = {(group, name): sha256(path) for group, entries in state_files(**paths).items() for path, name in entries}
        saved = {(entry["group"], entry["name"]): entry["sha256"] for entry in manifest["files"] if entry["group"] != DEFINITIONS}
        changed = sorted("/".join(key) for key in live.keys() | saved.keys() if live.get(key) != saved.get(key))
        if changed:
            older.append((archive, paths, changed))
            continue
        current.append(archive)
        if not has_characters(manifest):
            print(f"world without characters: {paths['world']} (no file at {paths['characters']}). If it has characters, "
                  "do not start the new release: the path is wrong and they are not backed up")
        for group, path in paths.items():
            covered[group].append(path)
    # A live backup is given for its database; its world still needs a backup taken after the server stopped.
    for archive, paths, changed in older:
        if (archive not in [known for _, known in databases] or
                any(path.resolve() not in resolved(covered[group]) for group, path in paths.items() if group != "accounts")):
            raise SystemExit(f"backup {archive} is older than the saved state ({', '.join(changed[:5])}); "
                             "with the server stopped make a new one: state_backup.py backup")
    return covered, current, sorted(databases)


def resolved(paths) -> list[Path]:
    return [Path(path).resolve() for path in paths]


def require_backup(archives: list[Path], given: dict[str, list[Path]], record: dict | None, args: argparse.Namespace,
                   ) -> tuple[dict[str, list[Path]], list[Path], Path | None]:
    """Refuse an activation that could not be undone. Returns the covered state paths, their backups and the newest
    definitions database script."""
    if args.no_saved_state:
        if archives or args.definitions_db or any(given.values()):
            raise SystemExit("--no-saved-state is only for a server that saves nothing; give --backup instead")
        covered, current, databases = {group: [] for group in given}, [], []
    else:
        covered, current, databases = backed_up_state(archives)
        missing = [str(path) + ("" if path.exists() else " (not found: check the path)")
                   for group, paths in given.items() for path in paths if path.resolve() not in resolved(covered[group])]
        if missing or not current:
            raise SystemExit("no backup of the saved state" + (f" ({', '.join(missing)})" if missing else "") +
                             "; a new release may write formats the old one cannot read. With the server stopped run "
                             "state_backup.py backup and pass it as --backup, or --no-saved-state for a server that saves "
                             "nothing (nothing was changed)")
    before = (record or {}).get("state", {})
    dropped = [path for group in ("characters", "world", "session") for path in before.get(group, [])
               if Path(path).resolve() not in resolved(covered[group])]
    if dropped and not args.fewer_worlds:
        raise SystemExit(f"the last activation also covered {', '.join(dropped)}; add a --backup of that world, or "
                         "--fewer-worlds when it is no longer used (nothing was changed)")
    for path in dropped:
        print(f"no longer covered: {path}")
    lost = [path for path in before.get("accounts", []) if Path(path).resolve() not in resolved(covered["accounts"])]
    if current and (lost or not covered["accounts"]):
        print("WARNING: no account file in the backup" + (f" ({', '.join(lost)})" if lost else "") +
              "; when the server uses LOGH7_ACCOUNTS_FILE, make the backup again with --accounts")
    if not databases:
        if args.definitions_db:
            raise SystemExit("no backup of the country definitions database; also pass the server's live backup as --backup "
                             "(nothing was changed)")
        return covered, current, None
    (seconds, _), database = databases[-1]
    created = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(seconds)) + " (this computer's time)"
    print(f"definitions database backup: {created} {database}")
    if not args.definitions_db:
        print("it is not used; add --definitions-db when full country definitions are published in that database")
        return covered, current, None
    if abs(time.time() - seconds) > DEFINITIONS_MAX_AGE_SECONDS and not args.accept_old_definitions:
        raise SystemExit(f"the definitions database backup was made at {created}, not within the last hour; definitions "
                         "published after it would be lost on the way back. Start the server, make a new live backup and stop "
                         "it again, or pass --accept-old-definitions when nothing was published since (nothing was changed)")
    script = next(entry["name"] for entry in load(database)["files"] if entry["group"] == DEFINITIONS)
    return covered, current, database / DEFINITIONS / script


def way_back(releases: Path, health: str | None, backups: list[str], script: str | None) -> str:
    """The commands that undo the last activation. Each indented line runs as printed."""
    lines = ["to go back, stop the server and " + RUN_LINES]
    lines += ["  " + tool_line("state_backup.py", health, "restore", "--force", Path(path).resolve()) for path in backups]
    if script:
        if str(Path(script).parent.parent) not in backups:
            lines += [f"never run state_backup.py restore on {Path(script).parent.parent}: its world files are older"]
        lines += definitions_lines(Path(script))
    return "\n".join([*lines, "then:", "  " + tool_line("server_release.py", health, "rollback", "--releases", releases.resolve())])


def switch(releases: Path, name: str, health: str | None, characters: list[Path] = (), worlds: list[Path] = (),
           definitions_db: bool = False, world_definition: Path | None = None, *, sessions: list[Path] = (),
           accounts: list[Path] = (), account_fame: Path | None = None, before=None) -> None:
    if server_running(health):
        raise SystemExit(f"server may be running ({health}); confirm it is stopped before switching releases")
    root = checked(releases, name)
    classes = release_classes(root)
    missing = [problem for path in characters for problem in unreadable(classes, path)]
    missing += [problem for path in worlds for problem in unreadable_headers(classes, path, None)]
    missing += unreadable_world_definition(classes, world_definition) + session_problems(classes, list(sessions))
    missing += [problem for path in accounts for problem in player_state_problems(classes, path, None)]
    missing += player_state_problems(classes, None, account_fame)
    if definitions_db and DEFINITIONS_READER not in classes:
        missing.append("country definitions database")
    if missing:
        raise SystemExit(f"release {name} cannot read the saved state ({', '.join(missing)}); "
                         "restore the pre-upgrade backup (state_backup.py restore, and the definitions database dump "
                         "when one is used) before switching, or choose a newer release")
    current = pointer(releases, "CURRENT")
    if current == name:
        print(f"{name} is already active")
        return
    if before:
        before()
    if current:
        write_file(releases / "PREVIOUS", current + "\n")
    write_file(releases / "CURRENT", name + "\n")
    print(f"active {name} (previous {current or '-'})")


def change_release(args: argparse.Namespace) -> None:
    releases = Path(args.releases)
    # Before anything is read: even an up-to-date backup says nothing about a running server.
    if server_running(args.health):
        raise SystemExit(f"server may be running ({args.health}); confirm it is stopped before switching releases")
    record_file = releases / SWITCH
    record = json.loads(record_file.read_text(encoding="utf-8")) if record_file.is_file() else None
    given = {"characters": [args.characters] if args.characters else [], "world": [args.world] if args.world else [],
             "session": args.session or [], "accounts": [args.accounts] if args.accounts else []}
    # Checked without a pairing backup: each store file is checked on its own.
    extra = {"world_definition": args.world_definition, "account_fame": args.account_fame}
    definitions_db = args.definitions_db
    current, previous = pointer(releases, "CURRENT"), pointer(releases, "PREVIOUS")
    backups, script = (record or {}).get("backups", []), (record or {}).get("definitions_script")
    activating = args.command == "activate" and args.name != current
    if args.command == "activate":
        name = args.name
        covered = {}
        if activating:
            covered, used, found = require_backup(args.backup or [], given, record, args)
            backups, script = [str(path.resolve()) for path in used], str(found.resolve()) if found else None
    else:
        if record is not None:
            # SWITCH.json is written first, then PREVIOUS, then CURRENT.
            if current == record["from"] and previous != record["to"]:
                raise SystemExit(f"the switch to {record['to']} did not finish and {current or 'no release'} is still active, so "
                                 f"there is nothing to roll back; run the same activate again, or go on with {current or 'none'}")
            if current != record["to"]:
                raise SystemExit(f"{current} is not the release the last activation switched to; use activate {previous} --backup")
            name = record["from"]
        else:
            name = previous
        if not name:
            raise SystemExit("no previous release to roll back to")
        if record is None and not args.no_saved_state and not any(given.values()):
            raise SystemExit("name the saved state to check (--characters, --world, --session, --accounts)")
        covered = {group: [Path(path) for path in paths] for group, paths in (record or {}).get("state", {}).items()}
        unknown = [str(path) for group, paths in given.items() for path in paths
                   if not path.exists() and path.resolve() not in resolved(covered.get(group, []))]
        if unknown:
            raise SystemExit(f"saved state not found: {', '.join(unknown)}; check the path")
        for key in extra:
            if extra[key] is None and (record or {}).get(key):
                extra[key] = Path(record[key])
        definitions_db = definitions_db or bool((record or {}).get("definitions_db"))

    def both(group: str) -> list[Path]:
        return list(dict.fromkeys(resolved([*given[group], *covered.get(group, [])])))

    state = {group: both(group) for group in given}

    def remember() -> None:
        write_file(record_file, json.dumps(
            {"from": current, "to": name, "backups": backups, "definitions_script": script, "definitions_db": definitions_db,
             "state": {group: [str(path) for path in paths] for group, paths in state.items()},
             **{key: str(path.resolve()) if path else None for key, path in extra.items()}}, ensure_ascii=False, indent=1) + "\n")

    try:
        switch(releases, name, args.health, state["characters"], state["world"], definitions_db, extra["world_definition"],
               sessions=state["session"], accounts=state["accounts"], account_fame=extra["account_fame"],
               before=remember if activating else None)
    except SystemExit as refusal:
        if args.command == "rollback" and backups:
            raise SystemExit(f"{refusal}\n{way_back(releases, args.health, backups, script)}") from None
        raise
    if activating and backups:
        print("covered: " + ", ".join(str(path) for path in state["world"]))
        if current:
            print(way_back(releases, args.health, backups, script))
        if extra["account_fame"]:
            print(f"keep your own copy of {extra['account_fame']}: a world backup does not hold it")


def classpath(args: argparse.Namespace) -> None:
    releases = Path(args.releases)
    current = pointer(releases, "CURRENT")
    if not current:
        raise SystemExit("no active release")
    print((checked(releases, current) / "lib" / "*").as_posix())


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description="Versioned game-server releases with activate/rollback.")
    parser.add_argument("--health", default=DEFAULT_HEALTH,
                        help="ops health URLs (space-separated) used to refuse a running server ('' to skip)")
    commands = parser.add_subparsers(dest="command", required=True)
    put = commands.add_parser("install")
    put.add_argument("build")
    put.add_argument("--releases", required=True)
    put.add_argument("--name", required=True)
    put.set_defaults(run=install)
    use = commands.add_parser("activate")
    use.add_argument("name")
    back = commands.add_parser("rollback")
    for change in (use, back):
        change.add_argument("--releases", required=True)
        change.add_argument("--characters", type=Path, help="LOGH7_CHARACTERS_FILE")
        change.add_argument("--world", type=Path, help="LOGH7_WORLD_STATE_DIR")
        change.add_argument("--world-definition", type=Path, help="LOGH7_WORLD_FILE")
        change.add_argument("--session", action="append", type=Path, help="LOGH7_SESSION_STORE_DIR (repeat for each session)")
        change.add_argument("--accounts", type=Path, help="LOGH7_ACCOUNTS_FILE")
        change.add_argument("--account-fame", type=Path, help="LOGH7_ACCOUNT_FAME_FILE")
        change.add_argument("--definitions-db", action="store_true",
                            help="full country definitions are published in PostgreSQL (not only colors)")
        change.add_argument("--no-saved-state", action="store_true", help="the server saves nothing, so there is nothing to back up")
        change.set_defaults(run=change_release)
    use.add_argument("--backup", action="append", type=Path,
                     help="state_backup.py backup taken after the server stopped (repeat for each world)")
    use.add_argument("--fewer-worlds", action="store_true",
                     help="a world of the last activation is no longer used and needs no backup")
    use.add_argument("--accept-old-definitions", action="store_true",
                     help="no definition was published after the given definitions database backup")
    path = commands.add_parser("classpath")
    path.add_argument("--releases", required=True)
    path.set_defaults(run=classpath)
    args = parser.parse_args(argv)
    args.run(args)


if __name__ == "__main__":
    sys.exit(main())

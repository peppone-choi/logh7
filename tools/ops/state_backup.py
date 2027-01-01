#!/usr/bin/env python3
"""Offline backup/restore of the game server's file state. Author: Peppone Choi.

The server keeps three file stores (docs/server/session-persistence.md): the world slots
(LOGH7_WORLD_STATE_DIR), the session checkpoint/journal (LOGH7_SESSION_STORE_DIR) and the
character file with its sibling stores (LOGH7_CHARACTERS_FILE + ``.*``). The ``*.world-owner``
markers bind those siblings to the absolute world directory, so a backup is restored to the
same paths only. The server must be stopped: a running server is refused through its ops
``/health`` endpoint, because the stores are only consistent with each other between runs.

    state_backup.py backup  --characters F --world D --session D [--accounts F] --out ARCHIVE_DIR
    state_backup.py verify  ARCHIVE_DIR
    state_backup.py restore ARCHIVE_DIR [--force]
    state_backup.py restore-to ARCHIVE_DIR --to EMPTY_INSTANCE_ROOT
    state_backup.py export  ARCHIVE_DIR --dest OTHER_DISK_OR_SHARE
    state_backup.py prune   BACKUP_ROOT --keep N

A world whose first character is not made yet has no character file. ``backup --no-characters`` records that and
``restore`` then also moves away a character file made later, so the world never meets characters it does not know.

``restore --force`` first moves the current files into ``ARCHIVE_DIR.replaced-<time>`` so the
replaced state can be put back. Lock files (``*.lock``) are never copied.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shlex
import shutil
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path

MANIFEST = "manifest.json"
# The server's default ops port and the one of the local test server.
DEFAULT_HEALTH = "http://127.0.0.1:47901/health http://127.0.0.1:47951/health"
FORMAT = "LOGH7-STATE-BACKUP-1"


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def shell_line(*words: object) -> str:
    """One command line that runs as printed (PowerShell on Windows, sh elsewhere)."""
    def quoted(word: str) -> str:
        if os.name != "nt":
            return shlex.quote(word)
        if "$" in word or "`" in word:  # PowerShell expands these inside double quotes.
            return "'" + word.replace("'", "''") + "'"
        return word if word and not set(word) - PLAIN else f'"{word}"'
    return " ".join(quoted(str(word)) for word in words)


PLAIN = set("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_=.")


def tool_line(script: str, health: str | None, *words: object) -> str:
    """A command line for a tool of this folder that checks the same health URLs as the current call."""
    checked = [] if health == DEFAULT_HEALTH else [f"--health={health or ''}"]
    return shell_line(Path(sys.executable).stem, Path(__file__).resolve().with_name(script), *checked, *words)


# Above every block of printed commands.
RUN_LINES = "run these lines one by one" + (" in PowerShell" if os.name == "nt" else "") + ", and stop when one fails:"


def definitions_lines(script: Path) -> list[str]:
    """How to put back only the definitions database: look at the target, keep what it holds now, then replace it."""
    script = script.resolve()
    archive = script.parent.parent
    kept = archive.with_name(f"{archive.name}.database-before-restore-{time.strftime('%Y%m%d-%H%M%S')}")
    return ["definitions database: first set PGHOST, PGPORT, PGDATABASE and PGUSER to the database of "
            "LOGH7_DEFINITIONS_JDBC_URL. Never write the password in a command; type it when asked or use the pgpass file.",
            "when that address has currentSchema=NAME, also set PGOPTIONS to: -c search_path=NAME",
            "check that the first line shows that database; the second keeps its present content (an existing folder is refused).",
            "when the third fails the database is unchanged: fix the cause and run only the third again. To go back another "
            "time, give the second a new folder name and leave the earlier folder alone:",
            "  " + shell_line("psql", "-c", "\\conninfo"),
            "  " + shell_line("pg_dump", "-Fd", "-f", kept),
            "  " + shell_line("psql", "-v", "ON_ERROR_STOP=1", "-1", "-f", script)]


def created_at(manifest: dict) -> tuple[int, int]:
    """(epoch seconds, nanoseconds) of a backup. Backups before 2027 have no offset: this computer's zone is assumed."""
    match = re.fullmatch(r"(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.(\d{1,9}))?(?:Z|([+-])(\d\d):(\d\d))?", manifest["created"])
    if not match:
        raise SystemExit(f"unreadable backup time: {manifest['created']}")
    moment = datetime.strptime(match[1], "%Y-%m-%dT%H:%M:%S")
    if match[3]:
        offset = timedelta(hours=int(match[4]), minutes=int(match[5]))
        moment = moment.replace(tzinfo=timezone(offset if match[3] == "+" else -offset))
    elif manifest["created"].endswith("Z"):
        moment = moment.replace(tzinfo=timezone.utc)
    return int(moment.timestamp()), int((match[2] or "0").ljust(9, "0"))


def server_running(urls: str | None) -> bool:
    """True when any of the space-separated health URLs may have a server behind it."""
    return any(answers(url) for url in (urls or "").split())


def answers(url: str) -> bool:
    """Require a refused connection before allowing offline mutation; HTTP errors still mean a live listener."""
    try:
        # Windows loopback refusal can arrive just after two seconds.
        with urllib.request.urlopen(url, timeout=5):
            return True
    except urllib.error.HTTPError as response:
        response.close()
        return True
    except urllib.error.URLError as failure:
        return not isinstance(failure.reason, ConnectionRefusedError)
    except OSError as failure:
        return not isinstance(failure, ConnectionRefusedError)


def account_files(accounts: Path) -> list[tuple[Path, str]]:
    """The account file and the sanctions and player inquiries the server keeps beside it, as far as they exist."""
    return [(p, p.name) for p in (accounts, *(accounts.with_name(accounts.name + end) for end in (".sanctions", ".inquiries")))
            if p.is_file()]


def state_files(characters: Path, world: Path, session: Path, accounts: Path | None = None) -> dict[str, list[tuple[Path, str]]]:
    """Group -> [(absolute file, relative name)] for every non-lock state file. The character file may not exist yet."""
    def tree(root: Path) -> list[tuple[Path, str]]:
        if not root.is_dir():
            raise SystemExit(f"state directory not found: {root}")
        return sorted((p, p.relative_to(root).as_posix()) for p in root.rglob("*")
                      if p.is_file() and not p.name.endswith(".lock"))
    siblings = [characters] if characters.is_file() else []
    siblings += sorted(p for p in characters.parent.glob(characters.name + ".*")
                       if p.is_file() and not p.name.endswith(".lock"))
    groups = {"characters": [(p, p.name) for p in siblings], "world": tree(world), "session": tree(session)}
    if accounts is not None:  # Operator account edits (LOGH7_ACCOUNTS_FILE) are state too.
        if not accounts.is_file():
            raise SystemExit(f"accounts file not found: {accounts}")
        groups["accounts"] = account_files(accounts)
    return groups


def surviving_files(characters: Path, world: Path, session: Path, accounts: Path | None) -> dict[str, list[tuple[Path, str]]]:
    """Like state_files, but only what still exists: a lost state volume must not block its own restore."""
    def tree(root: Path) -> list[tuple[Path, str]]:
        return sorted((p, p.relative_to(root).as_posix()) for p in root.rglob("*")
                      if p.is_file() and not p.name.endswith(".lock")) if root.is_dir() else []
    siblings = sorted(p for p in characters.parent.glob(characters.name + "*")
                      if p.is_file() and not p.name.endswith(".lock")
                      and (p.name == characters.name or p.name.startswith(characters.name + "."))) \
        if characters.parent.is_dir() else []
    groups = {"characters": [(p, p.name) for p in siblings], "world": tree(world), "session": tree(session)}
    if accounts is not None:
        groups["accounts"] = account_files(accounts)
    return groups


def has_characters(manifest: dict) -> bool:
    """False for a backup of a world without characters (a live backup shows it only by the absent file)."""
    return any(entry["group"] == "characters" and entry["name"] == manifest["characters"] for entry in manifest["files"])


def check_no_characters(characters: Path, world: Path, groups: dict[str, list[tuple[Path, str]]], confirmed: bool) -> None:
    """A world before its first character, or a mistyped path? Only the operator can tell, so an explicit yes is needed;
    what is surely wrong is refused even then."""
    folder, known = characters.parent, "check the path (LOGH7_CHARACTERS_FILE)"
    if not folder.is_dir():
        raise SystemExit(f"characters folder not found: {folder}; {known}")
    if characters.exists():
        raise SystemExit(f"not a file: {characters}; {known}")
    without_extension = characters.with_name(characters.name + ".properties")
    if without_extension.is_file():
        raise SystemExit(f"characters file not found: {characters}; the extension is missing: {without_extension}")
    ours, foreign = [], []
    for marker in folder.glob("*.world-owner"):
        fields = marker.read_text(encoding="utf-8").strip().split("\t")
        (ours if len(fields) == 2 and Path(fields[1]).resolve() == world.resolve() else foreign).append(marker.name)
    for name in ours:
        for suffix in (".navigation.world-owner", ".planet-stocks.world-owner"):
            used = folder / name.removesuffix(suffix)
            if name.endswith(suffix) and used != characters and used.is_file():
                raise SystemExit(f"characters file not found: {characters}; this world uses {used}")
    # Several sessions: each session folder has these fixed names without a prefix (SessionRuntimeConfiguration).
    bare, standard = {"navigation.world-owner", "planet-stocks.world-owner"}, folder / "characters.properties"
    if bare & set(ours) and standard.is_file():
        raise SystemExit(f"characters file not found: {characters}; this world's folder has {standard}")
    if not ours and bare & set(foreign):
        raise SystemExit(f"characters file not found: {characters}; {folder} belongs to another world than {world}; {known}")
    if not groups["world"] and not groups["session"]:
        raise SystemExit(f"nothing is saved at these paths (characters {characters}, world {world}); check the paths")
    if not confirmed:
        present = sorted(path.name for path in folder.iterdir() if path.is_file() and not path.name.endswith((".lock", ".world-owner")))
        raise SystemExit(f"characters file not found: {characters}. " +
                         ("The folder belongs to this world. " if ours else "Nothing shows that the folder belongs to this world. ") +
                         f"Files there: {', '.join(present[:10]) or 'none'}. Correct the path (LOGH7_CHARACTERS_FILE), or add "
                         "--no-characters when no character was made in this world yet")
    print(f"no characters file at {characters}: recorded as a world without characters")


def check_owner(characters: Path, world: Path) -> None:
    for marker in characters.parent.glob(characters.name + ".*.world-owner"):
        fields = marker.read_text(encoding="utf-8").strip().split("\t")
        if len(fields) != 2 or Path(fields[1]).resolve() != world.resolve():
            raise SystemExit(f"{marker.name} is bound to {fields[-1]}, not {world}")


def backup(args: argparse.Namespace) -> None:
    if server_running(args.health):
        raise SystemExit(f"server may be running ({args.health}); confirm it is stopped before a backup")
    characters, world, session = Path(args.characters).resolve(), Path(args.world).resolve(), Path(args.session).resolve()
    check_owner(characters, world)
    accounts = Path(args.accounts).resolve() if args.accounts else None
    out = Path(args.out)
    if out.exists():
        raise SystemExit(f"backup target already exists: {out}")
    roots = {"characters": characters.parent, "world": world, "session": session}
    if accounts is not None:
        roots["accounts"] = accounts.parent
    groups = state_files(characters, world, session, accounts)
    if not characters.is_file():
        check_no_characters(characters, world, groups, args.no_characters)
    elif args.no_characters:
        raise SystemExit(f"--no-characters was given, but there is a characters file: {characters}")
    files = []
    # Named only when complete: a full disk or a crash leaves ``.partial``, which the next try replaces.
    partial = out.with_name(out.name + ".partial")
    shutil.rmtree(partial, ignore_errors=True)
    for group, entries in groups.items():
        for source, name in entries:
            target = partial / group / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, target)
            files.append({"group": group, "name": name, "size": target.stat().st_size, "sha256": sha256(target)})
    seconds, nanos = divmod(time.time_ns(), 1_000_000_000)
    local = datetime.fromtimestamp(seconds).astimezone()
    created = f"{local:%Y-%m-%dT%H:%M:%S}.{nanos:09d}{local.isoformat()[19:]}"
    manifest = {"format": FORMAT, "created": created,
                "roots": {k: str(v) for k, v in roots.items()}, "characters": characters.name, "files": files}
    if accounts is not None:
        manifest["accounts"] = accounts.name
    if not has_characters(manifest):
        manifest["no_characters"] = True
    partial.mkdir(parents=True, exist_ok=True)
    (partial / MANIFEST).write_text(json.dumps(manifest, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    load(partial)
    partial.rename(out)
    print(f"backup {out}: {len(files)} files")


def load(archive: Path) -> dict:
    if not (archive / MANIFEST).is_file():
        raise SystemExit(f"not a finished backup (no {MANIFEST}): {archive}")
    manifest = json.loads((archive / MANIFEST).read_text(encoding="utf-8"))
    if manifest.get("format") != FORMAT:
        raise SystemExit(f"unsupported backup format: {manifest.get('format')}")
    bad = [f"{f['group']}/{f['name']}" for f in manifest["files"]
           if not (archive / f["group"] / f["name"]).is_file()
           or sha256(archive / f["group"] / f["name"]) != f["sha256"]]
    if bad:
        raise SystemExit("backup damaged: " + ", ".join(bad))
    if not has_characters(manifest) and not (manifest.get("no_characters") or manifest.get("live")):
        raise SystemExit(f"backup damaged: characters/{manifest['characters']} is not listed")
    return manifest


def export(args: argparse.Namespace) -> None:
    """Copy a verified backup to another place (a mounted remote share or disk) and verify the copy there."""
    source = Path(args.archive)
    load(source)
    target = Path(args.dest) / source.name
    if target.exists():
        raise SystemExit(f"export target already exists: {target}")
    partial = target.with_name(target.name + ".partial")
    shutil.rmtree(partial, ignore_errors=True)
    shutil.copytree(source, partial)
    load(partial)  # re-read every file from the destination medium before naming it complete
    partial.rename(target)
    print(f"exported {source} -> {target}")


# Clocks around the world differ by at most this much (UTC-12 to UTC+14).
ZONE_SPREAD_SECONDS = 26 * 3600


def prune(args: argparse.Namespace) -> None:
    """Keep the newest ``--keep`` verified backups directly under ROOT (by manifest time); remove older ones.

    A backup without a time zone may have been made in another zone than this computer's. Next to one with a zone its
    place is only sure when they are further apart than clocks can differ, and only a surely older backup is removed."""
    root = Path(args.root)
    backups = []
    for child in root.iterdir() if root.is_dir() else []:
        if (child / MANIFEST).is_file():
            manifest = json.loads((child / MANIFEST).read_text(encoding="utf-8"))
            if manifest.get("format") == FORMAT:
                zoned = re.search(r"(Z|[+-]\d\d:\d\d)$", manifest["created"]) is not None
                backups.append((created_at(manifest), child.name, child, zoned))
    backups.sort(reverse=True)
    if args.keep < 1:
        raise SystemExit("--keep must be at least 1")
    if len({zoned for *_, zoned in backups}) > 1:
        print("WARNING: some backups have no time zone; this computer's zone is assumed for them")
    removed = 0
    for place, ((seconds, _), _, old, zoned) in enumerate(backups):
        newer = sum(other_zoned == zoned or other[0] - seconds > ZONE_SPREAD_SECONDS
                    for other, _, _, other_zoned in backups[:place])
        if newer >= args.keep:
            shutil.rmtree(old)
            print(f"removed {old}")
            removed += 1
        elif place >= args.keep:
            print(f"WARNING: kept {old} too; without time zones it is not sure which backup is newer")
    print(f"kept {len(backups) - removed} of {len(backups)} backups")


def verify(args: argparse.Namespace) -> None:
    manifest = load(Path(args.archive))
    print(f"verified {args.archive}: {len(manifest['files'])} files")


def restore(args: argparse.Namespace) -> None:
    if server_running(args.health):
        raise SystemExit(f"server may be running ({args.health}); confirm it is stopped before a restore")
    archive = Path(args.archive)
    manifest = load(archive)
    roots = {k: Path(v) for k, v in manifest["roots"].items()}
    characters = roots["characters"] / manifest["characters"]
    accounts = roots["accounts"] / manifest["accounts"] if "accounts" in manifest else None
    # Siblings may be the only survivors and may not exist in the selected backup.
    surviving = surviving_files(characters, roots["world"], roots["session"], accounts)
    present = any(surviving.values()) or characters.exists() or (accounts is not None and accounts.exists()) or \
        any(roots[g].is_dir() and any(roots[g].iterdir()) for g in ("world", "session"))
    if present:
        if not args.force:
            raise SystemExit("state already exists at the backup paths; rerun with --force to replace it")
        base = f"{archive}.replaced-{time.strftime('%Y%m%d-%H%M%S')}"
        saved, number = Path(base), 1
        while True:  # Files kept by an earlier restore are never written over.
            try:
                saved.mkdir()
                break
            except FileExistsError:
                number += 1
                saved = Path(f"{base}-{number}")
        for group, entries in surviving.items():
            for source, name in entries:
                target = saved / group / name
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.move(str(source), target)
        print(f"replaced state moved to {saved}")
        if not has_characters(manifest) and (saved / "characters" / characters.name).is_file():
            print(f"the world had no characters at this backup, so {characters} was moved there too")
    restored = 0
    for entry in manifest["files"]:
        if entry["group"] == DEFINITIONS:
            continue
        target = roots[entry["group"]] / entry["name"]
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(archive / entry["group"] / entry["name"], target)
        if sha256(target) != entry["sha256"]:
            raise SystemExit(f"restore copy mismatch: {target}")
        restored += 1
    print(f"restored {restored} files from {archive}")
    definitions_hint(manifest, archive)


OWNER = "LOGH7-WORLD-OWNER-1"
# A live backup with LOGH7_DEFINITIONS_JDBC_URL also holds the definitions DB as one psql script. The file
# tools restore only files; the database is restored separately, into a DB with the same V1..Vn schema.
DEFINITIONS = "definitions"


def definitions_hint(manifest: dict, folder: Path) -> None:
    for entry in manifest["files"]:
        if entry["group"] == DEFINITIONS:
            script = (folder / DEFINITIONS / entry["name"]).resolve()
            print("definitions DB not restored here; with the server stopped " + RUN_LINES)
            print("\n".join(definitions_lines(script)))


def restore_to(args: argparse.Namespace) -> None:
    """Restore into a clean, separate instance root without touching the backup's original paths.

    Layout: ROOT/characters/<file and siblings>, ROOT/world, ROOT/session. Each ``*.world-owner`` marker that
    was bound to the backup's world directory is rebound to ROOT/world (the same format the server writes), so
    the restored instance opens its own copy and never the original store. ROOT must not already hold files.
    """
    archive = Path(args.archive)
    manifest = load(archive)
    root = Path(args.to).resolve()
    if root.exists() and any(root.iterdir()):
        raise SystemExit(f"restore target is not empty: {root}")
    source_world = Path(manifest["roots"]["world"]).resolve()
    roots = {"characters": root / "characters", "world": root / "world", "session": root / "session"}
    if "accounts" in manifest:
        roots["accounts"] = root / "accounts"
    if any(entry["group"] == DEFINITIONS for entry in manifest["files"]):
        roots[DEFINITIONS] = root / DEFINITIONS
    for path in roots.values():
        path.mkdir(parents=True, exist_ok=True)
    world = roots["world"].resolve()
    if any(c in str(world) for c in "\t\r\n"):
        raise SystemExit(f"unsupported restore path: {world}")
    rebound = 0
    for entry in manifest["files"]:
        source = archive / entry["group"] / entry["name"]
        target = roots[entry["group"]] / entry["name"]
        target.parent.mkdir(parents=True, exist_ok=True)
        if entry["group"] == "characters" and entry["name"].endswith(".world-owner"):
            fields = source.read_text(encoding="utf-8").strip().split("\t")
            if len(fields) != 2 or fields[0] != OWNER or Path(fields[1]).resolve() != source_world:
                raise SystemExit(f"{entry['name']} is not bound to the backup's world directory")
            # Bytes, not text mode: Windows text mode writes CRLF and the server trims only "\n".
            target.write_bytes(f"{OWNER}\t{world}\n".encode("utf-8"))
            rebound += 1
            continue
        shutil.copy2(source, target)
        if sha256(target) != entry["sha256"]:
            raise SystemExit(f"restore copy mismatch: {target}")
    characters = roots["characters"] / manifest["characters"]
    print(f"restored {len(manifest['files'])} files from {archive} into {root} ({rebound} world-owner markers rebound)")
    if not has_characters(manifest):
        print("the world had no characters at this backup; the server makes the file with the first one")
    print(f"LOGH7_CHARACTERS_FILE={characters}")
    print(f"LOGH7_WORLD_STATE_DIR={world}")
    print(f"LOGH7_SESSION_STORE_DIR={roots['session'].resolve()}")
    if "accounts" in manifest:
        print(f"LOGH7_ACCOUNTS_FILE={(roots['accounts'] / manifest['accounts']).resolve()}")
    definitions_hint(manifest, root)


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description="Offline backup/restore of the game server file state.")
    parser.add_argument("--health", default=DEFAULT_HEALTH,
                        help="ops health URLs (space-separated) used to refuse a running server ('' to skip)")
    commands = parser.add_subparsers(dest="command", required=True)
    take = commands.add_parser("backup")
    take.add_argument("--characters", required=True)
    take.add_argument("--world", required=True)
    take.add_argument("--session", required=True)
    take.add_argument("--out", required=True)
    take.add_argument("--accounts", help="LOGH7_ACCOUNTS_FILE (operator account edits); optional")
    take.add_argument("--no-characters", action="store_true",
                      help="no character was made in this world yet, so the characters file does not exist")
    take.set_defaults(run=backup)
    check = commands.add_parser("verify")
    check.add_argument("archive")
    check.set_defaults(run=verify)
    out = commands.add_parser("export")
    out.add_argument("archive")
    out.add_argument("--dest", required=True)
    out.set_defaults(run=export)
    keep = commands.add_parser("prune")
    keep.add_argument("root")
    keep.add_argument("--keep", type=int, required=True)
    keep.set_defaults(run=prune)
    put = commands.add_parser("restore")
    put.add_argument("archive")
    put.add_argument("--force", action="store_true")
    put.set_defaults(run=restore)
    clean = commands.add_parser("restore-to", help="restore into a clean separate instance root")
    clean.add_argument("archive")
    clean.add_argument("--to", required=True)
    clean.set_defaults(run=restore_to)
    args = parser.parse_args(argv)
    args.run(args)


if __name__ == "__main__":
    sys.exit(main())

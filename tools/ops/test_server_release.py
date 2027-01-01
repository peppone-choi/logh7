"""Checks for server_release.py. Author: Peppone Choi."""
import hashlib
import io
import json
import os
import re
import struct
import subprocess
import sys
import tempfile
import time
import unittest
import zipfile
from contextlib import redirect_stdout
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import server_release  # noqa: E402
import state_backup  # noqa: E402


class ServerReleaseTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        root = Path(self.temp.name)
        self.build = root / "install" / "app"
        (self.build / "lib").mkdir(parents=True)
        (self.build / "bin").mkdir()
        (self.build / "lib" / "app.jar").write_bytes(b"v1")
        self.releases = root / "releases"
        # These tests are about the format checks; BackupBeforeActivationTest covers the backup itself.
        backup = patch.object(server_release, "require_backup", lambda *args: ({}, [], None))
        backup.start()
        self.addCleanup(backup.stop)

    def tearDown(self):
        self.temp.cleanup()

    def tool(self, *args):
        out = io.StringIO()
        with redirect_stdout(out):
            server_release.main(["--health", "", *args])
        return out.getvalue().strip()

    def test_activate_rollback_and_classpath(self):
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "a")
        (self.build / "lib" / "app.jar").write_bytes(b"v2")
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "b")
        self.tool("activate", "a", "--releases", str(self.releases))
        self.tool("activate", "b", "--releases", str(self.releases))
        self.assertTrue(self.tool("classpath", "--releases", str(self.releases)).endswith("/b/lib/*"))
        self.tool("rollback", "--releases", str(self.releases))
        self.assertTrue(self.tool("classpath", "--releases", str(self.releases)).endswith("/a/lib/*"))
        self.assertEqual("b", (self.releases / "PREVIOUS").read_text().strip())

    def test_damaged_release_duplicate_name_and_running_server_are_refused(self):
        for name in ("current", "Previous", "CURRENT.", "switch.json", "b.partial", "b.PARTIAL."):
            with self.assertRaisesRegex(SystemExit, "bad release name"):
                self.tool("install", str(self.build), "--releases", str(self.releases), "--name", name)
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "a")
        with self.assertRaises(SystemExit):
            self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "a")
        (self.releases / "a" / "lib" / "app.jar").write_bytes(b"tampered")
        with self.assertRaises(SystemExit):
            self.tool("activate", "a", "--releases", str(self.releases))
        self.assertFalse((self.releases / "CURRENT").exists())
        original = server_release.server_running
        server_release.server_running = lambda _: True
        try:
            with self.assertRaises(SystemExit):
                self.tool("rollback", "--releases", str(self.releases))
        finally:
            server_release.server_running = original

    def test_rollback_to_a_release_that_cannot_read_v2_characters_is_refused(self):
        import zipfile
        with zipfile.ZipFile(self.build / "lib" / "gateway.jar", "w") as jar:
            jar.writestr("org/logh7/gateway/CharacterCreation.class", b"")
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "old")
        with zipfile.ZipFile(self.build / "lib" / "gateway.jar", "w") as jar:
            jar.writestr("org/logh7/gateway/CharacterProfile.class", b"")
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "new")
        characters = Path(self.temp.name) / "characters.properties"
        characters.write_text("#x\nmulti0=1008040000\n", encoding="latin-1")
        self.tool("activate", "old", "--releases", str(self.releases), "--characters", str(characters))
        self.tool("activate", "new", "--releases", str(self.releases), "--characters", str(characters))
        characters.write_text("#x\nmulti0=v2\\:generated\\:3\\:alliance\\:1008\n", encoding="latin-1")
        with self.assertRaises(SystemExit) as refused:
            self.tool("rollback", "--releases", str(self.releases), "--characters", str(characters))
        self.assertIn("character profile v2", str(refused.exception))
        self.assertEqual("new", (self.releases / "CURRENT").read_text().strip())
        # A later session generation is stored beside the base file and is checked too.
        characters.write_text("#x\nmulti0=1008040000\n", encoding="latin-1")
        later = characters.with_name(characters.name + ".session-2")
        later.write_text("#x\nmulti0=v2\\:generated\\:3\\:alliance\\:1008\n", encoding="latin-1")
        characters.with_name(characters.name + ".session-generation").write_text("2\n", encoding="latin-1")
        with self.assertRaises(SystemExit):
            self.tool("rollback", "--releases", str(self.releases), "--characters", str(characters))
        # After restoring the pre-upgrade characters the same rollback goes through.
        later.write_text("#x\nmulti0=1008040000\n", encoding="latin-1")
        self.tool("rollback", "--releases", str(self.releases), "--characters", str(characters))
        self.assertEqual("old", (self.releases / "CURRENT").read_text().strip())

    def test_store_header_must_be_an_exact_constant_of_the_target_reader(self):
        import zipfile

        def constant(text):
            data = text.encode()
            return b"\x01" + len(data).to_bytes(2, "big") + data

        reader = "org/logh7/persistence/FilePlanetStockStore.class"
        with zipfile.ZipFile(self.build / "lib" / "persistence.jar", "w") as jar:
            jar.writestr(reader, b"\xca\xfe" + constant("LOGH7-STOCK-4") + constant("LOGH7-STOCK-41"))
            jar.writestr("org/logh7/persistence/FileWorldStateStore.class", b"\xca\xfe" + constant("LOGH7-WORLD-1"))
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "old")
        with zipfile.ZipFile(self.build / "lib" / "persistence.jar", "w") as jar:
            jar.writestr(reader, b"\xca\xfe" + constant("LOGH7-STOCK-41") + constant("LOGH7-STOCK-42"))
            jar.writestr("org/logh7/persistence/FileWorldStateStore.class", b"\xca\xfe" + constant("LOGH7-WORLD-1"))
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "new")
        world = Path(self.temp.name) / "world"
        (world / "slot-0").mkdir(parents=True)
        (world / "slot-1").mkdir()
        (world / "CURRENT").write_text("LOGH7-WORLD-1\t0\t1\n", encoding="latin-1")
        # A newer file in the inactive slot (a failed update before CURRENT moved) does not block.
        (world / "slot-1" / "stocks.tsv").write_text("LOGH7-STOCK-99\t1\t2\n", encoding="latin-1")
        stocks = world / "slot-0" / "stocks.tsv"
        stocks.write_text("LOGH7-STOCK-41\t1\t2\n", encoding="latin-1")
        self.tool("activate", "old", "--releases", str(self.releases), "--world", str(world))
        stocks.write_text("LOGH7-STOCK-42\t1\t2\n", encoding="latin-1")
        self.tool("activate", "new", "--releases", str(self.releases), "--world", str(world))
        # "LOGH7-STOCK-4" is a prefix of the new header, but only an exact constant counts.
        with self.assertRaises(SystemExit) as refused:
            self.tool("rollback", "--releases", str(self.releases), "--world", str(world))
        self.assertIn("LOGH7-STOCK-42", str(refused.exception))
        self.assertEqual("new", (self.releases / "CURRENT").read_text().strip())

    def test_country_succession_header_rejects_a_release_with_only_country_offices(self):
        import zipfile
        reader = "org/logh7/persistence/FilePlanetStockStore.class"
        for name, header in (("offices", "LOGH7-STOCK-43"), ("succession", "LOGH7-STOCK-44")):
            data = header.encode()
            with zipfile.ZipFile(self.build / "lib" / "persistence.jar", "w") as jar:
                jar.writestr(reader, b"\x01" + len(data).to_bytes(2, "big") + data)
            self.tool("install", str(self.build), "--releases", str(self.releases), "--name", name)
        characters = Path(self.temp.name) / "characters.properties"
        stocks = characters.with_name(characters.name + ".planet-stocks")
        stocks.write_text("LOGH7-STOCK-44\t7\t0\n", encoding="utf-8")
        self.tool("activate", "succession", "--releases", str(self.releases), "--characters", str(characters))
        with self.assertRaises(SystemExit) as refused:
            self.tool("activate", "offices", "--releases", str(self.releases), "--characters", str(characters))
        self.assertIn("LOGH7-STOCK-44", str(refused.exception))
        self.assertEqual("succession", (self.releases / "CURRENT").read_text().strip())

    def test_country_trade_header_rejects_a_release_with_only_country_succession(self):
        import zipfile
        reader = "org/logh7/persistence/FilePlanetStockStore.class"
        for name, header in (("succession", "LOGH7-STOCK-44"), ("trade", "LOGH7-STOCK-45")):
            data = header.encode()
            with zipfile.ZipFile(self.build / "lib" / "persistence.jar", "w") as jar:
                jar.writestr(reader, b"\x01" + len(data).to_bytes(2, "big") + data)
            self.tool("install", str(self.build), "--releases", str(self.releases), "--name", name)
        characters = Path(self.temp.name) / "characters.properties"
        stocks = characters.with_name(characters.name + ".planet-stocks")
        stocks.write_text("LOGH7-STOCK-45\t7\t0\n", encoding="utf-8")
        self.tool("activate", "trade", "--releases", str(self.releases), "--characters", str(characters))
        with self.assertRaises(SystemExit) as refused:
            self.tool("activate", "succession", "--releases", str(self.releases), "--characters", str(characters))
        self.assertIn("LOGH7-STOCK-45", str(refused.exception))
        self.assertEqual("trade", (self.releases / "CURRENT").read_text().strip())

    def test_country_diplomacy_header_rejects_a_release_with_only_country_trade(self):
        import zipfile
        reader = "org/logh7/persistence/FilePlanetStockStore.class"
        for name, header in (("trade", "LOGH7-STOCK-45"), ("diplomacy", "LOGH7-STOCK-46")):
            data = header.encode()
            with zipfile.ZipFile(self.build / "lib" / "persistence.jar", "w") as jar:
                jar.writestr(reader, b"\x01" + len(data).to_bytes(2, "big") + data)
            self.tool("install", str(self.build), "--releases", str(self.releases), "--name", name)
        characters = Path(self.temp.name) / "characters.properties"
        stocks = characters.with_name(characters.name + ".planet-stocks")
        stocks.write_text("LOGH7-STOCK-46\t7\t0\n", encoding="utf-8")
        self.tool("activate", "diplomacy", "--releases", str(self.releases), "--characters", str(characters))
        with self.assertRaises(SystemExit) as refused:
            self.tool("activate", "trade", "--releases", str(self.releases), "--characters", str(characters))
        self.assertIn("LOGH7-STOCK-46", str(refused.exception))
        self.assertEqual("diplomacy", (self.releases / "CURRENT").read_text().strip())

    def test_country_suppression_and_independent_owner_require_matching_readers(self):
        import zipfile
        reader = "org/logh7/persistence/FilePlanetStockStore.class"
        releases = (("diplomacy", "LOGH7-STOCK-46"), ("suppression", "LOGH7-STOCK-47"),
                    ("independent", "LOGH7-STOCK-48"))
        for name, header in releases:
            data = header.encode()
            with zipfile.ZipFile(self.build / "lib" / "persistence.jar", "w") as jar:
                jar.writestr(reader, b"\x01" + len(data).to_bytes(2, "big") + data)
            self.tool("install", str(self.build), "--releases", str(self.releases), "--name", name)
        characters = Path(self.temp.name) / "characters.properties"
        stocks = characters.with_name(characters.name + ".planet-stocks")
        for (previous, _), (current, header) in zip(releases, releases[1:]):
            stocks.write_text(f"{header}\t7\t0\n", encoding="utf-8")
            self.tool("activate", current, "--releases", str(self.releases), "--characters", str(characters))
            with self.assertRaises(SystemExit) as refused:
                self.tool("activate", previous, "--releases", str(self.releases), "--characters", str(characters))
            self.assertIn(header, str(refused.exception))
            self.assertEqual(current, (self.releases / "CURRENT").read_text().strip())

    def test_definitions_database_needs_the_postgres_reader(self):
        import os
        import zipfile
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "old")
        with zipfile.ZipFile(self.build / "lib" / "persistence.jar", "w") as jar:
            jar.writestr("org/logh7/persistence/PostgresCountryDefinitions.class", b"\xca\xfe")
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "new")
        self.tool("activate", "new", "--releases", str(self.releases), "--definitions-db")
        with self.assertRaises(SystemExit) as refused:
            self.tool("activate", "old", "--releases", str(self.releases), "--definitions-db")
        self.assertIn("country definitions database", str(refused.exception))
        self.assertEqual("new", (self.releases / "CURRENT").read_text().strip())
        # The same JDBC variable also serves the color-only database, so it alone does not refuse.
        saved = os.environ.get("LOGH7_DEFINITIONS_JDBC_URL")
        os.environ["LOGH7_DEFINITIONS_JDBC_URL"] = "jdbc:postgresql://127.0.0.1/test"
        try:
            self.tool("activate", "old", "--releases", str(self.releases))
        finally:
            if saved is None:
                os.environ.pop("LOGH7_DEFINITIONS_JDBC_URL")
            else:
                os.environ["LOGH7_DEFINITIONS_JDBC_URL"] = saved

    def test_world_definition_schema_needs_a_matching_reader(self):
        import zipfile

        def constant(text):
            data = text.encode()
            return b"\x01" + len(data).to_bytes(2, "big") + data

        reader = "org/logh7/engine/Galaxy$Companion.class"
        with zipfile.ZipFile(self.build / "lib" / "engine.jar", "w") as jar:
            jar.writestr(reader, b"\xca\xfe" + constant("Country starts require world schema 1"))
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "old")
        with zipfile.ZipFile(self.build / "lib" / "engine.jar", "w") as jar:
            jar.writestr(reader, b"\xca\xfe" + constant("Country starts require world schema 2"))
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "new")
        world = Path(self.temp.name) / "world.properties"
        world.write_text("schema=1\nsystems=1\n", encoding="utf-8")
        self.tool("activate", "old", "--releases", str(self.releases), "--world-definition", str(world))
        world.write_text("schema=2\nstart.country.42=100\n", encoding="utf-8")
        self.tool("activate", "new", "--releases", str(self.releases), "--world-definition", str(world))
        with self.assertRaises(SystemExit) as refused:
            self.tool("rollback", "--releases", str(self.releases), "--world-definition", str(world))
        self.assertIn("world schema 2", str(refused.exception))
        # Properties semantics: a colon separator and a later duplicate both yield schema 2.
        for text in ("schema:2\n", "schema=1\nschema=2\n", "# schema=1\nsche\\\n  ma = 2\n"):
            world.write_text(text, encoding="utf-8")
            with self.assertRaises(SystemExit):
                self.tool("activate", "old", "--releases", str(self.releases), "--world-definition", str(world))
        world.write_text("systems=1\n", encoding="utf-8")
        with self.assertRaises(SystemExit):
            self.tool("activate", "new", "--releases", str(self.releases), "--world-definition", str(world))
        world.write_text("schema=5\n", encoding="utf-8")
        with self.assertRaises(SystemExit) as unknown:
            self.tool("activate", "new", "--releases", str(self.releases), "--world-definition", str(world))
        self.assertIn("unknown world schema 5", str(unknown.exception))
        self.assertEqual("new", (self.releases / "CURRENT").read_text().strip())
        world.write_text("schema=4\nstart.unaffiliated=2489\nstart.unaffiliated.style=alliance\n", encoding="utf-8")
        with self.assertRaisesRegex(SystemExit, "world schema 4"):
            self.tool("activate", "new", "--releases", str(self.releases), "--world-definition", str(world))
        with zipfile.ZipFile(self.build / "lib" / "engine.jar", "w") as jar:
            jar.writestr(reader, b"\xca\xfe" + constant("Unaffiliated starts require world schema 4"))
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "unaffiliated")
        self.tool("activate", "unaffiliated", "--releases", str(self.releases), "--world-definition", str(world))
        self.assertEqual("unaffiliated", (self.releases / "CURRENT").read_text().strip())

    def test_initial_owner_world_requires_schema_three_reader_and_preserves_current_on_refusal(self):
        import zipfile
        reader = "org/logh7/engine/Galaxy$Companion.class"
        def constant(text):
            encoded = text.encode("utf-8")
            return b"\x01" + len(encoded).to_bytes(2, "big") + encoded
        with zipfile.ZipFile(self.build / "lib" / "engine.jar", "w") as jar:
            jar.writestr(reader, b"\xca\xfe" + constant("Country starts require world schema 2"))
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "old-world")
        with zipfile.ZipFile(self.build / "lib" / "engine.jar", "w") as jar:
            jar.writestr(reader, b"\xca\xfe" + constant("Country starts require world schema 2")
                         + constant("Initial owners require world schema 3"))
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "new-world")
        world = Path(self.temp.name) / "world.properties"
        world.write_text("schema=3\nbase.0.owner=C:42\n", encoding="utf-8")
        self.tool("activate", "new-world", "--releases", str(self.releases), "--world-definition", str(world))
        with self.assertRaises(SystemExit) as refused:
            self.tool("activate", "old-world", "--releases", str(self.releases), "--world-definition", str(world))
        self.assertIn("world schema 3", str(refused.exception))
        self.assertEqual("new-world", (self.releases / "CURRENT").read_text().strip())

    def test_country_mail_blocks_an_old_reader_across_all_saved_generations(self):
        import zipfile
        reader = "org/logh7/persistence/FileCommunicationStore.class"
        characters = Path(self.temp.name) / "characters.properties"
        characters.write_text("", encoding="utf-8")
        mail = characters.with_name(characters.name + ".mail.session-7")
        mail.write_bytes(bytes.fromhex("4c374d34") + b"fixture")
        with zipfile.ZipFile(self.build / "lib" / "persistence.jar", "w") as jar:
            jar.writestr(reader, b"\xca\xfe\x03" + bytes.fromhex("4c374d33"))
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "old-mail")
        with zipfile.ZipFile(self.build / "lib" / "persistence.jar", "w") as jar:
            jar.writestr(reader, b"\xca\xfe\x03" + bytes.fromhex("4c374d34"))
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "new-mail")
        self.tool("activate", "new-mail", "--releases", str(self.releases), "--characters", str(characters))
        with self.assertRaises(SystemExit) as refused:
            self.tool("activate", "old-mail", "--releases", str(self.releases), "--characters", str(characters))
        self.assertIn("mail country format 4", str(refused.exception))
        self.assertEqual("new-mail", (self.releases / "CURRENT").read_text().strip())
        mail.write_bytes(bytes.fromhex("4c374d33") + b"old fixture")
        self.tool("activate", "old-mail", "--releases", str(self.releases), "--characters", str(characters))

    @staticmethod
    def int_class(field, value, text="unused"):
        """Minimal class file: one int field with a ConstantValue, an unrelated larger int and a string."""
        def utf8(data):
            return b"\x01" + struct.pack(">H", len(data)) + data
        return (bytes.fromhex("cafebabe0000003d0007") + utf8(field.encode()) + utf8(b"I") + utf8(b"ConstantValue") +
                b"\x03" + struct.pack(">I", value) + b"\x03" + struct.pack(">I", 99_000_000) + utf8(text.encode()) +
                bytes.fromhex("00000000000000000001001a0001000200010003000000020004"))

    def test_stock_and_navigation_files_over_the_limit_of_the_target_are_refused(self):
        readers = (("FilePlanetStockStore", "LOGH7-STOCK-1", "stocks.tsv", ".planet-stocks"),
                   ("FileNavigationStore", "LOGH7-NAV-1", "navigation.tsv", ".navigation"))
        for name in ("old", "new"):
            with zipfile.ZipFile(self.build / "lib" / "persistence.jar", "w") as jar:
                jar.writestr("org/logh7/persistence/FileWorldStateStore.class",
                             self.int_class("OTHER", 1, "LOGH7-WORLD-1"))
                for store, header, *_ in readers:
                    jar.writestr(f"org/logh7/persistence/{store}.class",
                                 self.int_class("MAX_BYTES" if name == "new" else "OTHER", 5_000_000, header))
            self.tool("install", str(self.build), "--releases", str(self.releases), "--name", name)
        world = Path(self.temp.name) / "world"
        (world / "slot-0").mkdir(parents=True)
        (world / "CURRENT").write_text("LOGH7-WORLD-1\t0\t1\n", encoding="latin-1")
        characters = Path(self.temp.name) / "characters.properties"
        characters.write_text("", encoding="latin-1")
        options = ("--releases", str(self.releases), "--world", str(world), "--characters", str(characters))
        for _, header, slot_name, suffix in readers:
            for path in (world / "slot-0" / slot_name, characters.with_name(characters.name + suffix)):
                line = f"{header}\t1\t2\n".encode()
                path.write_bytes(line.ljust(4_000_000, b"x"))
                self.tool("activate", "old", *options)
                path.write_bytes(line.ljust(4_000_001, b"x"))
                self.tool("activate", "new", *options)
                with self.assertRaisesRegex(SystemExit, f"4000001 bytes in {path.name} .the target reads 4000000"):
                    self.tool("rollback", *options)
                path.write_bytes(line.ljust(5_000_001, b"x"))
                with self.assertRaisesRegex(SystemExit, "the target reads 5000000"):
                    self.tool("activate", "new", *options)
                path.unlink()

    def test_rollback_checks_all_session_frames_and_does_not_change_pointers_on_refusal(self):
        def codec_class(schema):
            return self.int_class("SCHEMA", schema)

        def frame(schema, size=11):
            payload = (struct.pack(">I", schema) + b"fixture").ljust(size, b"x")
            return struct.pack(">I", len(payload)) + payload + hashlib.sha256(payload).digest()

        for schema, name in ((2, "old"), (3, "new")):
            with zipfile.ZipFile(self.build / "lib" / "persistence.jar", "w") as jar:
                jar.writestr(server_release.SESSION_CODEC, codec_class(schema))
            self.tool("install", str(self.build), "--releases", str(self.releases), "--name", name)
        alpha, beta = (Path(self.temp.name) / name for name in ("alpha", "beta"))
        for folder in (alpha, beta):
            folder.mkdir()
            (folder / "session.checkpoint").write_bytes(frame(2))
            (folder / "session.journal").write_bytes(frame(1))
        options = ("--releases", str(self.releases), "--session", str(alpha), "--session", str(beta))
        self.tool("activate", "old", *options)
        journal = beta / "session.journal"
        journal.write_bytes(frame(2) + frame(3))
        self.tool("activate", "new", *options)
        with self.assertRaisesRegex(SystemExit, "unsupported session schema 3"):
            self.tool("rollback", *options)
        journal.write_bytes(frame(2)[:-1])
        with self.assertRaisesRegex(SystemExit, "invalid session frame checksum"):
            self.tool("rollback", *options)
        journal.write_bytes(frame(2))
        checkpoint = beta / "session.checkpoint"
        checkpoint.write_bytes(frame(2) * 2)
        with self.assertRaisesRegex(SystemExit, "invalid session checkpoint frame count"):
            self.tool("rollback", *options)
        self.assertEqual("new", (self.releases / "CURRENT").read_text().strip())
        self.assertEqual("old", (self.releases / "PREVIOUS").read_text().strip())
        checkpoint.write_bytes(frame(2))
        self.tool("rollback", *options)
        self.assertEqual("old", (self.releases / "CURRENT").read_text().strip())

        # Journal segments: every file is checked, and a release without segments is refused even when
        # the switch stopped before the checkpoint changed its schema.
        with zipfile.ZipFile(self.build / "lib" / "persistence.jar", "w") as jar:
            jar.writestr(server_release.SESSION_CODEC, codec_class(4))
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "segmented")
        segment = beta / f"session.journal.{5:020d}"
        segment.write_bytes(b"")
        self.tool("activate", "segmented", *options)
        with self.assertRaisesRegex(SystemExit, "segments need session schema 4"):
            self.tool("rollback", *options)
        checkpoint.write_bytes(frame(4))
        previous = beta / "session.checkpoint.previous"
        previous.write_bytes(frame(3))
        segment.write_bytes(frame(3) * 2)
        self.tool("activate", "segmented", *options)
        with self.assertRaisesRegex(SystemExit, "unsupported session schema 4"):
            self.tool("rollback", *options)
        segment.write_bytes(frame(3)[:-1])
        with self.assertRaisesRegex(SystemExit, "invalid session frame checksum"):
            self.tool("activate", "segmented", *options)
        segment.write_bytes(frame(3))
        previous.write_bytes(frame(3) * 2)
        with self.assertRaisesRegex(SystemExit, "invalid session checkpoint frame count"):
            self.tool("activate", "segmented", *options)
        # Two states fit in a checkpoint of a release with segments; a journal record keeps the older limit.
        over = 8 * 1024 * 1024 + 1
        previous.write_bytes(frame(3, over))
        checkpoint.write_bytes(frame(4, 2 * over - 2))
        self.tool("activate", "segmented", *options)
        checkpoint.write_bytes(frame(4, 2 * over - 1))
        with self.assertRaisesRegex(SystemExit, "invalid session frame length"):
            self.tool("activate", "segmented", *options)
        checkpoint.write_bytes(frame(4))
        segment.write_bytes(frame(3, over))
        with self.assertRaisesRegex(SystemExit, "invalid session frame length"):
            self.tool("activate", "segmented", *options)
        previous.unlink()
        segment.unlink()
        checkpoint.write_bytes(frame(2, over))
        with self.assertRaisesRegex(SystemExit, "invalid session frame length"):
            self.tool("activate", "old", *options)

    def test_hashed_accounts_reserved_names_and_shared_fame_are_checked_without_printing_secrets(self):
        def constant(value):
            data = value.encode()
            return b"\x01" + len(data).to_bytes(2, "big") + data

        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "old")
        jar_path = self.build / "lib" / "gateway.jar"
        with zipfile.ZipFile(jar_path, "w") as jar:
            jar.writestr(server_release.ACCOUNT_PASSWORD, constant("pbkdf2-sha256"))
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "hashed")
        with zipfile.ZipFile(jar_path, "a") as jar:
            jar.writestr(server_release.FILE_ACCOUNTS, constant("pbkdf2-sha256:removed") + constant(":recovery-v1:"))
            jar.writestr(server_release.FAME_STORAGE, constant("LOGH7-ACCOUNT-FAME-1"))
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "new")
        accounts = Path(self.temp.name) / "accounts.properties"
        fame = accounts.with_name("account-fame.properties")
        accounts.write_text("test=plain\n", encoding="utf-8")
        options = ("--releases", str(self.releases), "--accounts", str(accounts))
        self.tool("activate", "old", *options)
        accounts.write_text("test=pbkdf2-sha256\\:1\\:salt\\:secret-test-hash\n", encoding="utf-8")
        self.tool("activate", "hashed", *options)
        with self.assertRaisesRegex(SystemExit, "hashed account passwords") as refused:
            self.tool("rollback", *options)
        self.assertNotIn("secret-test-hash", str(refused.exception))
        accounts.write_text("test=pbkdf2-sha256\\:removed\n", encoding="utf-8")
        fame.write_text("@format=LOGH7-ACCOUNT-FAME-1\n", encoding="utf-8")
        options += ("--account-fame", str(fame))
        self.tool("activate", "new", *options)
        with self.assertRaisesRegex(SystemExit, "reserved account names.*unsupported shared account fame format"):
            self.tool("rollback", *options)
        fame.write_text("@format=LOGH7-ACCOUNT-FAME-10\n", encoding="utf-8")
        with self.assertRaisesRegex(SystemExit, "unsupported shared account fame format"):
            self.tool("activate", "new", *options)
        accounts.write_text("test=pbkdf2-sha256:1:salt:hash:recovery-v1:private-digest\n", encoding="utf-8")
        options = ("--releases", str(self.releases), "--accounts", str(accounts))
        self.tool("activate", "new", *options)
        with self.assertRaisesRegex(SystemExit, "account recovery codes") as refused:
            self.tool("rollback", *options)
        self.assertNotIn("private-digest", str(refused.exception))

    def test_a_release_without_sanctions_is_refused_only_while_one_is_running(self):
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "old")
        with zipfile.ZipFile(self.build / "lib" / "gateway.jar", "w") as jar:
            jar.writestr(server_release.ACCOUNT_SANCTIONS, b"")
        self.tool("install", str(self.build), "--releases", str(self.releases), "--name", "new")
        accounts = Path(self.temp.name) / "accounts.properties"
        accounts.write_text("test=plain\n", encoding="utf-8")
        sanctions = accounts.with_name("accounts.properties.sanctions")
        options = ("--releases", str(self.releases), "--accounts", str(accounts))
        self.tool("activate", "old", *options)
        sanctions.write_text("@count=1\nsuspend.test=99999999999999\n", encoding="utf-8")
        self.tool("activate", "new", *options)
        with self.assertRaisesRegex(SystemExit, "running account sanctions"):
            self.tool("rollback", *options)
        for damaged in ("", "@count=1\n", "suspend.test=1\n", "@count=1\nsuspend.test=1"):
            sanctions.write_text(damaged, encoding="utf-8")
            with self.assertRaisesRegex(SystemExit, "unreadable player state file"):
                self.tool("rollback", *options)
        sanctions.write_text("@count=1\nsuspend.test=1\n", encoding="utf-8")
        self.tool("rollback", *options)


class BackupBeforeActivationTest(unittest.TestCase):
    """A release that writes a newer format is only reachable with a way back."""
    CODEC = "org/logh7/persistence/SessionCodec.class"

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name) / "운영 폴더"
        self.releases, self.state = self.root / "releases", self.root / "state"
        for name, schema in (("old", 3), ("new", 4)):
            lib = self.root / f"build-{name}" / "lib"
            lib.mkdir(parents=True)
            with zipfile.ZipFile(lib / "persistence.jar", "w") as jar:
                jar.writestr(self.CODEC, ServerReleaseTest.int_class("SCHEMA", schema))
            self.release("install", lib.parent, "--name", name)
        self.characters, self.world, self.session = (self.state / name for name in ("characters.properties", "world", "session"))
        self.world.mkdir(parents=True)
        self.session.mkdir()
        self.characters.write_text("pilot=1008040000\n")
        (self.world / "CURRENT").write_text("world")
        self.save(3)

    def save(self, schema):
        payload = struct.pack(">I", schema) + b"state"
        frame = struct.pack(">I", len(payload)) + payload + hashlib.sha256(payload).digest()
        (self.session / "session.checkpoint").write_bytes(frame)
        (self.session / "session.journal").write_bytes(frame)

    def release(self, command, *args):
        out = io.StringIO()
        with redirect_stdout(out):
            server_release.main(["--health", "", command, *map(str, args), "--releases", str(self.releases)])
        return out.getvalue()

    def back_up(self, name, *options):
        archive = self.root / name
        with redirect_stdout(io.StringIO()):
            state_backup.main(["--health", "", "backup", *options, "--characters", str(self.characters), "--world", str(self.world),
                               "--session", str(self.session), "--out", str(archive)])
        return archive

    def active(self):
        return server_release.pointer(self.releases, "CURRENT")

    def test_an_update_needs_a_current_backup_and_rollback_remembers_the_state(self):
        self.release("activate", "old", "--backup", self.back_up("first"))
        for options in ((), ("--characters", self.characters), ("--session", self.session), ("--no-saved-state", "--world", self.world)):
            with self.subTest(options=options), self.assertRaisesRegex(SystemExit, "backup"):
                self.release("activate", "new", *options)
        before = self.back_up("before")
        self.save(3)
        with (self.session / "session.journal").open("ab") as journal:  # played on after the backup
            journal.write((self.session / "session.checkpoint").read_bytes())
        with self.assertRaisesRegex(SystemExit, "older than the saved state .session/session.journal"):
            self.release("activate", "new", "--backup", before)
        self.assertEqual("old", self.active())
        latest = self.back_up("latest")
        damaged = self.back_up("damaged")
        (damaged / "world" / "CURRENT").write_text("x")
        with self.assertRaisesRegex(SystemExit, "backup damaged"):
            self.release("activate", "new", "--backup", damaged)
        self.assertIn(str(latest), self.release("activate", "new", "--backup", latest))
        self.assertEqual("new", self.active())

        self.save(4)  # the new release moved to its own format
        with self.assertRaisesRegex(SystemExit, r"unsupported session schema 4[\s\S]*latest"):
            self.release("rollback")
        self.assertEqual("new", self.active())
        with redirect_stdout(io.StringIO()):
            state_backup.main(["--health", "", "restore", str(latest), "--force"])
        self.release("rollback")
        self.assertEqual("old", self.active())
        # Going forward again is a new update, not a second rollback.
        with self.assertRaisesRegex(SystemExit, "use activate new --backup"):
            self.release("rollback")

    def test_existing_state_is_backed_up_before_the_first_activation(self):
        with self.assertRaisesRegex(SystemExit, "no backup of the saved state"):
            self.release("activate", "new", "--session", self.session)
        self.assertIsNone(self.active())

    def test_a_server_without_saved_state_says_so(self):
        for name in ("old", "new"):
            with self.assertRaisesRegex(SystemExit, "--no-saved-state"):
                self.release("activate", name)
            self.assertIsNone(self.active())
        self.release("activate", "old", "--no-saved-state")
        self.release("activate", "new", "--no-saved-state")
        self.release("rollback")
        self.assertEqual("old", self.active())

    def test_the_definitions_database_needs_its_own_backup(self):
        latest = self.back_up("latest")
        with self.assertRaisesRegex(SystemExit, "definitions database"):
            self.release("activate", "new", "--backup", latest, "--definitions-db")

    def live(self, name, created=None):
        """What the running server's backup adds: the definitions database, and no mark for a missing character file."""
        archive = self.back_up(name)
        script = archive / "definitions" / "definitions.sql"
        script.parent.mkdir()
        script.write_text(f"-- {name}\n")
        file = archive / "manifest.json"
        manifest = json.loads(file.read_text(encoding="utf-8"))
        manifest.pop("no_characters", None)
        manifest["live"] = True
        manifest["created"] = created or manifest["created"]
        manifest["files"].append({"group": "definitions", "name": script.name, "size": script.stat().st_size,
                                  "sha256": state_backup.sha256(script)})
        file.write_text(json.dumps(manifest), encoding="utf-8")
        return archive

    def run_printed(self, text):
        """Run every printed tool line exactly as shown, where the text says to, and return the PostgreSQL lines."""
        lines = [line.strip() for line in text.splitlines() if line.startswith("  ")]
        database = [line for line in lines if line.startswith(("psql", "pg_dump"))]
        for line in lines:
            if line not in database:
                shell = ["powershell", "-NoProfile", "-Command", line] if os.name == "nt" else ["sh", "-c", line]
                subprocess.run(shell, check=True, capture_output=True)
        return database

    def with_definitions_reader(self, name):
        with zipfile.ZipFile(self.root / f"build-{name}" / "lib" / "persistence.jar", "a") as jar:
            jar.writestr(server_release.DEFINITIONS_READER, b"")
        self.release("install", self.root / f"build-{name}", "--name", name + "-db")

    def test_the_printed_way_back_restores_the_newest_save_and_only_the_database_of_the_live_backup(self):
        self.with_definitions_reader("old")
        self.with_definitions_reader("new")
        self.release("activate", "old-db", "--backup", self.back_up("first"))
        live = self.live("live")
        self.characters.write_text("pilot=played-on\n")  # between the live backup and the stop
        with self.assertRaisesRegex(SystemExit, "older than the saved state"):  # its world has no other backup
            self.release("activate", "new-db", "--backup", live, "--definitions-db")
        latest = self.back_up("latest")
        for order in ((live, latest), (latest, live)):
            out = self.release("activate", "new-db", "--definitions-db", *(x for path in order for x in ("--backup", path)))
            record = json.loads((self.releases / "SWITCH.json").read_text(encoding="utf-8"))
            self.assertEqual([str(latest.resolve())], record["backups"])
            self.assertEqual(str((live / "definitions" / "definitions.sql").resolve()), record["definitions_script"])
            self.assertIn("definitions database backup: " + time.strftime("%Y-"), out)
            self.characters.write_text("pilot=new-format\n")
            self.save(4)
            with self.assertRaises(SystemExit) as refused:
                self.release("rollback")
            def timeless(text):  # the folder name for the present database holds the time of printing
                return re.sub(r"before-restore-\d{8}-\d{6}", "before-restore", text).strip()
            self.assertEqual(timeless(out[out.index("to go back"):]), timeless(str(refused.exception).split("\n", 1)[1]))
            expected = [timeless(line) for line in state_backup.definitions_lines(live / "definitions" / "definitions.sql")
                        if line.startswith("  ")]
            self.assertEqual(3, len(expected))  # look at the target, keep it, replace it
            self.assertIn("live.database-before-restore", expected[1])
            self.assertEqual(expected, [timeless(line) for line in self.run_printed(out)])
            self.assertIn("Never write the password in a command", out)
            self.assertEqual("pilot=played-on\n", self.characters.read_text())
            self.assertEqual("old-db", self.active())

    def test_an_old_definitions_backup_needs_an_explicit_yes(self):
        self.with_definitions_reader("new")
        old = self.live("old-live", "2026-12-31T00:00:00.000000000")
        options = ("--backup", self.back_up("latest"), "--backup", old, "--definitions-db")
        with self.assertRaisesRegex(SystemExit, "made at 2026-12-31 00:00:00.*--accept-old-definitions"):
            self.release("activate", "new-db", *options)
        self.assertIsNone(self.active())
        # Without --definitions-db the old database is neither checked nor offered on the way back.
        self.release("activate", "old", *options[:2])
        out = self.release("activate", "new", *options[:4])
        self.assertIn("it is not used", out)
        self.assertNotIn("psql", out)
        self.release("rollback")
        self.assertIn("2026-12-31 00:00:00", self.release("activate", "new-db", *options, "--accept-old-definitions"))

    def test_the_age_of_a_definitions_backup_counts_its_time_zone(self):
        self.with_definitions_reader("new")
        latest = self.back_up("latest")
        now = datetime.now(timezone.utc)
        old = {hours: self.live(f"old{hours}", (now - timedelta(hours=2)).astimezone(timezone(timedelta(hours=hours)))
                                .isoformat(timespec="seconds")) for hours in (-5, 9)}
        for archive in old.values():
            with self.assertRaisesRegex(SystemExit, "not within the last hour"):
                self.release("activate", "new-db", "--backup", latest, "--backup", archive, "--definitions-db")
        # The newest in real time wins, although its local clock reads hours earlier than the other one's.
        fresh = self.live("fresh", now.astimezone(timezone(timedelta(hours=-5))).isoformat(timespec="seconds"))
        out = self.release("activate", "new-db", "--backup", latest, "--backup", old[9], "--backup", fresh, "--definitions-db")
        self.assertIn(str(fresh), out)

    def test_two_worlds_one_without_characters_are_both_covered_and_restored(self):
        first = (self.characters, self.world, self.session)
        alpha = self.back_up("alpha")
        beta = self.state / "beta"
        self.characters, self.world, self.session = beta / "characters.properties", beta / "world", beta / "session"
        self.world.mkdir(parents=True)
        self.session.mkdir()
        (self.world / "CURRENT").write_text("beta")
        self.save(3)
        both = ("--backup", alpha, "--backup", self.back_up("beta", "--no-characters"))
        out = self.release("activate", "old", *both)
        self.assertIn(f"world without characters: {self.world.resolve()}", out)
        self.assertIn(str(self.world.resolve()), out)
        self.assertIn("WARNING: no account file", out)
        with self.assertRaisesRegex(SystemExit, "the last activation also covered .*beta.*--fewer-worlds"):
            self.release("activate", "new", "--backup", alpha)
        with self.assertRaisesRegex(SystemExit, "the last activation also covered"):
            self.release("activate", "new", "--no-saved-state")
        self.assertEqual("old", self.active())
        out = self.release("activate", "new", *both)
        # Both worlds move on, and the second gets its first character.
        self.save(4)
        self.characters.write_text("pilot=first\n")
        made, (self.characters, self.world, self.session) = self.characters, first
        self.save(4)
        self.run_printed(out)
        self.assertEqual("old", self.active())
        self.assertFalse(made.exists())
        self.assertEqual("pilot=first\n", next(self.root.glob("beta.replaced-*/characters/*")).read_text())
        self.assertEqual("pilot=1008040000\n", self.characters.read_text())
        # A character made after the backup makes that backup old.
        made.write_text("pilot=second\n")
        with self.assertRaisesRegex(SystemExit, "older than the saved state .characters/characters.properties"):
            self.release("activate", "new", *both)
        self.assertIn("no longer covered", self.release("activate", "new", "--backup", alpha, "--fewer-worlds"))

    def test_mistyped_state_paths_are_named(self):
        latest = self.back_up("latest")
        typo = self.characters.with_name("charcters.properties")
        with self.assertRaisesRegex(SystemExit, "charcters.properties .not found: check the path"):
            self.release("activate", "new", "--backup", latest, "--characters", typo)
        self.release("activate", "old", "--backup", latest)
        self.release("activate", "new", "--backup", latest)
        with self.assertRaisesRegex(SystemExit, "saved state not found"):
            self.release("rollback", "--characters", typo)

    def test_a_switch_stopped_between_the_pointers_is_recognized(self):
        latest = self.back_up("latest")
        real = server_release.write_file

        def stop_at(name):
            def write(path, text):
                if path.name == name:
                    raise OSError("power loss")
                real(path, text)
            return patch.object(server_release, "write_file", write)

        with stop_at("CURRENT"), self.assertRaises(OSError):
            self.release("activate", "old", "--backup", latest)
        with self.assertRaisesRegex(SystemExit, "did not finish and no release is still active"):
            self.release("rollback")
        self.release("activate", "old", "--backup", latest)
        for pointer in ("PREVIOUS", "CURRENT"):
            with self.subTest(stopped_before=pointer):
                with stop_at(pointer), self.assertRaises(OSError):
                    self.release("activate", "new", "--backup", latest)
                with self.assertRaisesRegex(SystemExit, "the switch to new did not finish and old is still active"):
                    self.release("rollback")
                self.assertEqual("old", self.active())
        self.release("activate", "new", "--backup", latest)
        with stop_at("CURRENT"), self.assertRaises(OSError):
            self.release("rollback")
        self.release("rollback")  # an unfinished rollback is simply run again
        self.assertEqual("old", self.active())

    def test_interrupted_steps_leave_the_old_release_and_can_be_repeated(self):
        self.release("activate", "old", "--backup", self.back_up("first"))
        latest = self.back_up("latest")
        with patch.object(server_release.os, "fsync", side_effect=OSError("disk full")):
            with self.assertRaises(OSError):
                self.release("activate", "new", "--backup", latest)
        self.assertEqual("old", self.active())
        self.release("activate", "new", "--backup", latest)
        with patch.object(state_backup.shutil, "copy2", side_effect=OSError("disk full")):
            with self.assertRaises(OSError):
                self.back_up("later")
        self.assertFalse((self.root / "later").exists())
        self.back_up("later")
        with patch.object(server_release, "sha256", side_effect=OSError("disk full")):
            with self.assertRaises(OSError):
                self.release("install", self.root / "build-new", "--name", "newer")
        with self.assertRaisesRegex(SystemExit, "release not installed"):
            self.release("activate", "newer", "--backup", self.back_up("again"))
        self.release("install", self.root / "build-new", "--name", "newer")


if __name__ == "__main__":
    unittest.main()

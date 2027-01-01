"""Checks for state_backup.py. Author: Peppone Choi."""
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import state_backup  # noqa: E402


class StateBackupTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        root = Path(self.temp.name)
        self.state = root / "state"
        self.world = self.state / "world"
        self.session = self.state / "session"
        self.characters = self.state / "characters.properties"
        (self.world / "slot-1").mkdir(parents=True)
        self.session.mkdir()
        (self.world / "CURRENT").write_text("LOGH7-WORLD-1\t1\t1\n")
        (self.world / "slot-1" / "stocks.tsv").write_text("stocks\n")
        (self.world / "slot-1" / "stocks.tsv.lock").write_text("")
        (self.session / "session.journal").write_bytes(b"\x00journal")
        (self.session / "session.lock").write_text("")
        self.characters.write_text("characters\n")
        self.owner = Path(f"{self.characters}.navigation.world-owner")
        self.owner.write_text(f"LOGH7-WORLD-OWNER-1\t{self.world.resolve()}\n")
        self.archive = root / "backup"

    def tearDown(self):
        self.temp.cleanup()

    def run_tool(self, *args):
        state_backup.main(["--health", "", *args])

    def take(self, *options):
        self.run_tool("backup", *options, "--characters", str(self.characters), "--world", str(self.world),
                      "--session", str(self.session), "--out", str(self.archive))

    def test_backup_skips_locks_and_restore_needs_force_and_keeps_replaced_state(self):
        self.take()
        names = sorted(p.relative_to(self.archive).as_posix() for p in self.archive.rglob("*") if p.is_file())
        self.assertEqual(["characters/characters.properties", "characters/characters.properties.navigation.world-owner",
                          "manifest.json", "session/session.journal", "world/CURRENT", "world/slot-1/stocks.tsv"], names)
        (self.world / "slot-1" / "stocks.tsv").write_text("changed\n")
        with self.assertRaises(SystemExit):
            self.run_tool("restore", str(self.archive))
        self.run_tool("restore", str(self.archive), "--force")
        self.assertEqual("stocks\n", (self.world / "slot-1" / "stocks.tsv").read_text())
        replaced = next(self.archive.parent.glob("backup.replaced-*"))
        self.assertEqual("changed\n", (replaced / "world" / "slot-1" / "stocks.tsv").read_text())

    def test_damaged_backup_and_foreign_world_owner_are_refused(self):
        self.take()
        (self.archive / "world" / "CURRENT").write_text("tampered\n")
        with self.assertRaises(SystemExit):
            self.run_tool("verify", str(self.archive))
        self.owner.write_text("LOGH7-WORLD-OWNER-1\tE:\\elsewhere\\world\n")
        with self.assertRaises(SystemExit):
            self.run_tool("backup", "--characters", str(self.characters), "--world", str(self.world),
                          "--session", str(self.session), "--out", str(self.archive) + "2")

    def test_export_verifies_the_copy_and_prune_keeps_the_newest(self):
        self.take()
        remote = self.archive.parent / "remote"
        remote.mkdir()
        self.run_tool("export", str(self.archive), "--dest", str(remote))
        self.run_tool("verify", str(remote / "backup"))
        with self.assertRaises(SystemExit):
            self.run_tool("export", str(self.archive), "--dest", str(remote))
        root = self.archive.parent / "daily"
        root.mkdir()
        # Cross a second boundary and give the oldest archive the highest name.
        for name, instant in (("c", 1_700_000_000_999_999_999), ("b", 1_700_000_001_000_000_000),
                              ("a", 1_700_000_001_000_000_001)):
            with patch.object(state_backup.time, "time_ns", return_value=instant):
                self.run_tool("backup", "--characters", str(self.characters), "--world", str(self.world),
                              "--session", str(self.session), "--out", str(root / name))
        (root / "unrelated").mkdir()
        self.run_tool("prune", str(root), "--keep", "2")
        self.assertEqual(["a", "b", "unrelated"], sorted(p.name for p in root.iterdir()))

    def test_restore_to_a_clean_instance_rebinds_the_owner_and_leaves_the_original_alone(self):
        self.take()
        before = {p: p.read_bytes() for p in self.state.rglob("*") if p.is_file()}
        clean = self.archive.parent / "clean"
        self.run_tool("restore-to", str(self.archive), "--to", str(clean))
        self.assertEqual(before, {p: p.read_bytes() for p in self.state.rglob("*") if p.is_file()})
        self.assertEqual("stocks\n", (clean / "world" / "slot-1" / "stocks.tsv").read_text())
        self.assertEqual(b"\x00journal", (clean / "session" / "session.journal").read_bytes())
        self.assertFalse((clean / "world" / "slot-1" / "stocks.tsv.lock").exists())
        marker = clean / "characters" / "characters.properties.navigation.world-owner"
        # Exact bytes: the server trims only a trailing LF, so a CRLF would corrupt the path.
        self.assertEqual(f"LOGH7-WORLD-OWNER-1\t{(clean / 'world').resolve()}\n".encode("utf-8"), marker.read_bytes())
        # A non-empty target is refused (only a clean instance), and so is a damaged archive.
        with self.assertRaises(SystemExit):
            self.run_tool("restore-to", str(self.archive), "--to", str(clean))
        (self.archive / "session" / "session.journal").write_bytes(b"\x01journal")
        with self.assertRaises(SystemExit):
            self.run_tool("restore-to", str(self.archive), "--to", str(self.archive.parent / "clean2"))
        self.assertFalse((self.archive.parent / "clean2").exists())

    def test_accounts_file_is_backed_up_restored_in_place_and_into_a_clean_instance(self):
        accounts = self.state.parent / "accounts.properties"
        accounts.write_text("qa1=pbkdf2-sha256:1:aa:bb\n")
        self.run_tool("backup", "--characters", str(self.characters), "--world", str(self.world),
                      "--session", str(self.session), "--accounts", str(accounts), "--out", str(self.archive))
        self.assertTrue((self.archive / "accounts" / "accounts.properties").is_file())
        accounts.write_text("qa1=changed\n")
        self.run_tool("restore", str(self.archive), "--force")
        self.assertEqual("qa1=pbkdf2-sha256:1:aa:bb\n", accounts.read_text())
        clean = self.archive.parent / "clean-accounts"
        self.run_tool("restore-to", str(self.archive), "--to", str(clean))
        self.assertEqual("qa1=pbkdf2-sha256:1:aa:bb\n", (clean / "accounts" / "accounts.properties").read_text())

    def test_a_lost_state_volume_is_restored_even_when_only_the_account_file_survives(self):
        accounts = self.state.parent / "accounts.properties"
        accounts.write_text("qa1=kept\n")
        sanctions = accounts.with_name("accounts.properties.sanctions")
        sanctions.write_text("mute.qa1=1\n")
        inquiries = accounts.with_name("accounts.properties.inquiries")
        inquiries.write_text("{}")
        self.run_tool("backup", "--characters", str(self.characters), "--world", str(self.world),
                      "--session", str(self.session), "--accounts", str(accounts), "--out", str(self.archive))
        import shutil
        shutil.rmtree(self.state)  # the game-state volume is gone; the account file elsewhere survives
        accounts.write_text("qa1=newer\n")
        sanctions.write_text("mute.qa1=2\n")
        inquiries.write_text("newer")
        self.run_tool("restore", str(self.archive), "--force")
        self.assertEqual("stocks\n", (self.world / "slot-1" / "stocks.tsv").read_text())
        self.assertEqual("qa1=kept\n", accounts.read_text())
        self.assertEqual("mute.qa1=1\n", sanctions.read_text())
        self.assertEqual("{}", inquiries.read_text())
        replaced = next(self.archive.parent.glob("backup.replaced-*"))
        self.assertEqual("qa1=newer\n", (replaced / "accounts" / "accounts.properties").read_text())

    def test_orphaned_sanctions_require_force_and_are_preserved_before_restore(self):
        accounts = self.state.parent / "accounts.properties"
        accounts.write_text("qa1=kept\n")
        sanctions = accounts.with_name("accounts.properties.sanctions")
        self.run_tool("backup", "--characters", str(self.characters), "--world", str(self.world),
                      "--session", str(self.session), "--accounts", str(accounts), "--out", str(self.archive))
        self.assertFalse((self.archive / "accounts" / sanctions.name).exists())
        import shutil
        shutil.rmtree(self.state)
        accounts.unlink()
        sanctions.write_text("mute.qa1=1893456000000\n")
        with self.assertRaisesRegex(SystemExit, "state already exists"):
            self.run_tool("restore", str(self.archive))
        self.assertFalse(accounts.exists())
        self.assertEqual("mute.qa1=1893456000000\n", sanctions.read_text())
        self.run_tool("restore", str(self.archive), "--force")
        self.assertEqual("qa1=kept\n", accounts.read_text())
        self.assertEqual("stocks\n", (self.world / "slot-1" / "stocks.tsv").read_text())
        self.assertFalse(sanctions.exists())
        replaced = next(self.archive.parent.glob("backup.replaced-*"))
        self.assertEqual("mute.qa1=1893456000000\n", (replaced / "accounts" / sanctions.name).read_text())

    def test_a_live_backup_with_the_definitions_db_restores_files_and_points_at_the_script(self):
        import io
        import json
        from contextlib import redirect_stdout
        self.take()
        # A live backup with LOGH7_DEFINITIONS_JDBC_URL adds definitions/definitions.sql to the manifest.
        script = self.archive / "definitions" / "definitions.sql"
        script.parent.mkdir()
        script.write_text("-- LOGH7-DEFINITIONS-BACKUP-1\n")
        manifest = json.loads((self.archive / "manifest.json").read_text(encoding="utf-8"))
        manifest["files"].append({"group": "definitions", "name": "definitions.sql", "size": script.stat().st_size,
                                  "sha256": state_backup.sha256(script)})
        (self.archive / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")
        self.run_tool("verify", str(self.archive))
        (self.world / "slot-1" / "stocks.tsv").write_text("changed\n")
        out = io.StringIO()
        with redirect_stdout(out):
            self.run_tool("restore", str(self.archive), "--force")
        self.assertEqual("stocks\n", (self.world / "slot-1" / "stocks.tsv").read_text())
        self.assertIn("restored 5 files", out.getvalue())
        self.assertIn(str(script.resolve()), out.getvalue())
        self.assertRegex(out.getvalue(), r"pg_dump -Fd -f .*backup\.database-before-restore-\d{8}-\d{6}")
        self.assertIn("run only the third again", out.getvalue())
        self.assertIn("-c search_path=NAME", out.getvalue())
        clean = self.archive.parent / "clean-definitions"
        out = io.StringIO()
        with redirect_stdout(out):
            self.run_tool("restore-to", str(self.archive), "--to", str(clean))
        self.assertEqual(script.read_bytes(), (clean / "definitions" / "definitions.sql").read_bytes())
        self.assertIn(str((clean / "definitions" / "definitions.sql").resolve()), out.getvalue())
        script.write_text("tampered\n")
        with self.assertRaises(SystemExit):
            self.run_tool("verify", str(self.archive))

    def test_a_world_without_characters_is_backed_up_and_a_later_character_file_is_moved_away(self):
        import io
        import json
        from contextlib import redirect_stdout
        self.characters.unlink()
        with self.assertRaisesRegex(SystemExit, "The folder belongs to this world.*--no-characters"):
            self.take()
        out = io.StringIO()
        with redirect_stdout(out):
            self.take("--no-characters")
        self.assertIn("recorded as a world without characters", out.getvalue())
        self.assertTrue(json.loads((self.archive / "manifest.json").read_text(encoding="utf-8"))["no_characters"])
        self.characters.write_text("made later\n")
        out = io.StringIO()
        with redirect_stdout(out):
            self.run_tool("restore", str(self.archive), "--force")
        self.assertIn("was moved there too", out.getvalue())
        self.assertFalse(self.characters.exists())
        self.assertTrue(self.owner.exists())
        replaced = next(self.archive.parent.glob("backup.replaced-*"))
        self.assertEqual("made later\n", (replaced / "characters" / self.characters.name).read_text())
        # Without the mark an offline backup that lacks the file is a damaged one.
        manifest = self.archive / "manifest.json"
        manifest.write_text(manifest.read_text(encoding="utf-8").replace('"no_characters": true', '"x": true'), encoding="utf-8")
        with self.assertRaisesRegex(SystemExit, "backup damaged"):
            self.run_tool("verify", str(self.archive))

    def test_a_mistyped_characters_path_is_told_apart_from_a_world_without_characters(self):
        real = self.characters
        with self.assertRaisesRegex(SystemExit, "there is a characters file"):
            self.take("--no-characters")
        # Surely wrong, so refused even with the explicit yes.
        self.characters = real.with_name("charcters.properties")
        with self.assertRaisesRegex(SystemExit, "this world uses .*characters.properties"):
            self.take("--no-characters")
        self.characters = real.with_name("characters")
        with self.assertRaisesRegex(SystemExit, "the extension is missing: .*characters.properties"):
            self.take("--no-characters")
        self.characters = self.state / "missing" / real.name
        with self.assertRaisesRegex(SystemExit, "characters folder not found"):
            self.take()
        self.assertFalse(self.archive.exists())
        # Several sessions: the markers in a session folder have no prefix.
        self.owner = self.owner.rename(self.state / "navigation.world-owner")
        self.characters = real.with_name("charcters.properties")
        for options in ((), ("--no-characters",)):
            with self.assertRaisesRegex(SystemExit, "this world's folder has .*characters.properties"):
                self.take(*options)
        hidden = real.rename(self.state / "pilots.txt")
        with self.assertRaisesRegex(SystemExit, "belongs to this world. Files there: pilots.txt.*--no-characters"):
            self.take()
        hidden.rename(real)
        self.owner.write_text("LOGH7-WORLD-OWNER-1\t" + str(self.state.parent / "beta" / "world") + "\n")
        with self.assertRaisesRegex(SystemExit, "belongs to another world"):
            self.take("--no-characters")
        self.owner.unlink()
        with self.assertRaisesRegex(SystemExit, "Nothing shows that the folder belongs to this world"):
            self.take()
        self.assertFalse(self.archive.exists())
        empty = self.state.parent / "empty"
        (empty / "world").mkdir(parents=True)
        (empty / "session").mkdir()
        with self.assertRaisesRegex(SystemExit, "nothing is saved"):
            self.run_tool("backup", "--no-characters", "--characters", str(empty / "c"), "--world", str(empty / "world"),
                          "--session", str(empty / "session"), "--out", str(empty / "out"))

    def test_two_restores_in_one_second_keep_both_replaced_states(self):
        self.take()
        with patch.object(state_backup.time, "strftime", return_value="20270101-000000"):
            for text in ("first\n", "second\n", "third\n"):
                self.characters.write_text(text)
                self.run_tool("restore", str(self.archive), "--force")
        kept = [(self.archive.parent / f"backup.replaced-20270101-000000{end}" / "characters" / self.characters.name).read_text()
                for end in ("", "-2", "-3")]
        self.assertEqual(["first\n", "second\n", "third\n"], kept)

    def test_backup_times_compare_across_time_zones_and_old_backups_stay_readable(self):
        import json
        import re
        import time
        self.take()
        manifest = json.loads((self.archive / "manifest.json").read_text(encoding="utf-8"))
        self.assertRegex(manifest["created"], r"\.\d{9}[+-]\d\d:\d\d$")
        self.assertLess(abs(time.time() - state_backup.created_at(manifest)[0]), 60)

        def at(text):
            return state_backup.created_at({"created": text})
        self.assertEqual(at("2027-01-01T09:00:00.000000005+09:00"), at("2027-01-01T00:00:00.000000005Z"))
        self.assertEqual(at("2027-01-01T09:00:00.000000005+09:00"), at("2026-12-31T19:00:00.000000005-05:00"))
        self.assertEqual((1798761600, 5), at("2027-01-01T00:00:00.000000005+00:00"))
        self.assertEqual((int(time.mktime((2026, 11, 3, 1, 2, 3, 0, 0, -1))), 4), at("2026-11-03T01:02:03.000000004"))
        with self.assertRaisesRegex(SystemExit, "unreadable backup time"):
            at("yesterday")

    def test_prune_removes_only_what_is_surely_older_when_time_zones_are_missing(self):
        import io
        import json
        from contextlib import redirect_stdout

        def prune(keep, **times):
            with tempfile.TemporaryDirectory() as folder:
                for name, created in times.items():
                    (Path(folder) / name).mkdir()
                    (Path(folder) / name / "manifest.json").write_text(json.dumps({"format": state_backup.FORMAT, "created": created}))
                out = io.StringIO()
                with redirect_stdout(out):
                    self.run_tool("prune", folder, "--keep", str(keep))
                return sorted(path.name for path in Path(folder).iterdir()), out.getvalue()
        zoned = "2027-01-10T12:00:00+00:00"
        left, out = prune(1, zoned=zoned, near="2027-01-10T02:00:00", far="2027-01-07T00:00:00")
        self.assertEqual(["near", "zoned"], left)
        self.assertIn("WARNING: some backups have no time zone", out)
        self.assertIn("not sure which backup is newer", out)
        self.assertIn("kept 2 of 3", out)
        # Whichever of the two sorts first, neither is removed.
        self.assertEqual(["near", "zoned"], prune(1, zoned=zoned, near="2027-01-11T06:00:00")[0])
        # Two surely newer ones settle it, and backups of one kind need no warning.
        self.assertEqual(["b", "c"], prune(2, a="2027-01-10T01:00:00", b="2027-01-10T02:00:00", c="2027-01-10T03:00:00")[0])
        self.assertNotIn("WARNING", prune(1, a=zoned, b="2027-01-10T12:00:00+09:00")[1])

    def test_running_server_is_refused(self):
        original = state_backup.server_running
        state_backup.server_running = lambda url: True
        try:
            with self.assertRaises(SystemExit):
                self.take()
        finally:
            state_backup.server_running = original


if __name__ == "__main__":
    unittest.main()

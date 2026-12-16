"""Проверки восстановления на отдельной копии скриптов и фиктивных данных."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


@unittest.skipUnless(shutil.which("bash") and shutil.which("tar"), "нужны bash и tar")
class SnapshotTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        scripts = self.root / "scripts"
        scripts.mkdir()
        for name in ("snapshot.sh", "restore-snapshot.sh"):
            shutil.copyfile(Path(__file__).resolve().parents[3] / "scripts" / name, scripts / name)
        # Одинаковая секунда независимо от скорости машины.
        date = self.root / "date"
        date.write_text("#!/bin/sh\necho 20261201-120000\n")
        date.chmod(0o755)
        self.env = dict(os.environ, PATH=str(self.root) + os.pathsep + os.environ["PATH"])

    def script(self, name, *args, check=True):
        return subprocess.run(["bash", "scripts/" + name + ".sh", *args], env=self.env,
                              cwd=self.root, timeout=10, capture_output=True, check=check)

    def test_collision_and_partial_restore(self):
        item = self.root / "a file"
        other = self.root / "other"
        item.write_text("first")
        other.write_text("before")
        self.script("snapshot", "same")
        item.write_text("second")
        self.script("snapshot", "same")
        snapshots = self.root / ".snapshots"
        archives = list(snapshots.glob("*/worktree.tar.gz"))
        self.assertEqual(2, len(archives))
        for archive in archives:
            self.assertEqual(0, archive.stat().st_mode & 0o077)
        first = snapshots / "20261201-120000-same"
        os.utime(first / "worktree.tar.gz", (1, 1))
        (snapshots / "incomplete").mkdir()
        listing = self.script("restore-snapshot", "--list").stdout.decode()
        self.assertNotIn("incomplete", listing)
        self.assertIn("same-", listing.splitlines()[1])
        item.write_text("third")
        other.write_text("after")
        self.script("restore-snapshot", "latest", "--only", "a file")
        self.assertEqual("second", item.read_text())
        self.script("restore-snapshot", first.name, "--only", "./a file")
        self.assertEqual("first", item.read_text())
        self.assertEqual("after", other.read_text())

    def test_bad_arguments_do_not_create_a_new_latest(self):
        self.script("snapshot")
        for args in (("--only",), ("--only", ""), ("--only", "../missing"),
                     ("--only", "."), ("--only", "././"), ("--typo",),
                     ("--only", "scripts", "--only", "date")):
            result = self.script("restore-snapshot", "latest", *args, check=False)
            self.assertEqual(2, result.returncode)
        self.assertEqual(1, len(list((self.root / ".snapshots").iterdir())))

    def test_missing_member_does_not_replace_latest(self):
        item = self.root / "scripts" / "example.txt"
        item.write_text("before")
        self.script("snapshot")
        item.write_text("after")
        result = self.script("restore-snapshot", "latest", "--only", "missing", check=False)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(1, len(list((self.root / ".snapshots").iterdir())))
        self.script("restore-snapshot", "latest", "--only", "./scripts//./example.txt")
        self.assertEqual("before", item.read_text())

    def test_incomplete_archive_keeps_current_files(self):
        item = self.root / "example.txt"
        item.write_text("before")
        self.script("snapshot")
        archive = next((self.root / ".snapshots").glob("*/worktree.tar.gz"))
        archive.write_bytes(archive.read_bytes()[:-4])
        item.write_text("after")
        result = self.script("restore-snapshot", "latest", check=False)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual("after", item.read_text())
        self.assertEqual(1, len(list((self.root / ".snapshots").iterdir())))

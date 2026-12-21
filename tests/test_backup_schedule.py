#!/usr/bin/env python3
"""Check when automatic backups are due, in several time zones and when the clocks change.

Requires Python 3 and a JDK. No phone, server or third-party libraries. Everything is built in a
temporary folder.
"""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
SOURCES = [ROOT / "app/src/main/java/com/jpitsg/sysman/BackupSchedule.java",
           ROOT / "tests/backup/BackupScheduleTests.java"]


def main():
    with tempfile.TemporaryDirectory(prefix="sysman-backup-schedule-") as folder:
        subprocess.run(["javac", "-encoding", "UTF-8", "-source", "8", "-target", "8", "-Xlint:-options",
                        "-d", folder] + [str(path) for path in SOURCES], check=True)
        subprocess.run(["java", "-XX:-UsePerfData", "-cp", folder, "com.jpitsg.sysman.BackupScheduleTests"],
                       check=True)


if __name__ == "__main__":
    main()

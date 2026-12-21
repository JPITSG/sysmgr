#!/usr/bin/env python3
"""Run the calendar and contacts sync code against sample files and a pretend server and phone.

Requires Python 3, a JDK and the Android SDK platform (for the column names only).
No phone, network or third-party libraries. Everything is built in a temporary folder.
"""
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "app/src/main/java/com/jpitsg/sysman"
PLAIN = ["CalendarAddress", "ContactMapper", "ContactWriter", "ContentLines", "CssColors", "DavClient", "DavException",
         "DavFormat", "DavHttp", "DavNote", "DavSyncEngine", "DavText", "DavUrl", "DavXml", "EventMapper",
         "EventWriter", "Fingerprint", "TimeZones"]
PLATFORM = Path(os.environ.get("ANDROID_HOME", "/opt/android-sdk")) / "platforms" \
    / os.environ.get("PLATFORM", "android-36") / "android.jar"


def main():
    with tempfile.TemporaryDirectory(prefix="sysman-dav-tests-") as folder:
        sources = [str(SOURCE / (name + ".java")) for name in PLAIN]
        sources += [str(path) for path in sorted((ROOT / "tests/dav").glob("*.java"))]
        subprocess.run(["javac", "-encoding", "UTF-8", "-source", "8", "-target", "8", "-Xlint:-options", "-nowarn",
                        "-bootclasspath", str(PLATFORM), "-d", folder] + sources, check=True)
        subprocess.run(["java", "-XX:-UsePerfData", "-Duser.timezone=Europe/Vienna", "-cp", folder,
                        "com.jpitsg.sysman.DavTests"], check=True)


if __name__ == "__main__":
    main()

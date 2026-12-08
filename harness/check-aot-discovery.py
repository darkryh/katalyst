#!/usr/bin/env python3
"""Compare an application's AOT plan with runtime discovery (a Gradle installation directory or a fat jar)."""

import argparse
import os
from pathlib import Path
import shlex
import sys


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("installation", type=Path)
    parser.add_argument("--launcher", help="Name of the Gradle start script in bin/")
    parser.add_argument("packages", nargs="*", help="Scan packages (defaults to the plan's roots)")
    args = parser.parse_args()
    installation = args.installation.resolve()
    java_home = os.environ.get("JAVA_HOME")
    java = str(Path(java_home) / "bin" / "java") if java_home else "java"
    if installation.is_file() and installation.suffix == ".jar":
        # A single-archive (Shadow / fat jar) deployment: the archive is the whole classpath.
        os.execvp(java, [java, "-cp", str(installation), "io.github.darkryh.katalyst.di.aot.AotDiscoveryCheck", *args.packages])
    launcher = installation / "bin" / (args.launcher or installation.name)
    if not launcher.is_file() and args.launcher is None:
        candidates = [path for path in launcher.parent.glob("*") if path.is_file() and path.suffix != ".bat"]
        if len(candidates) == 1:
            launcher = candidates[0]
    if not launcher.is_file():
        parser.error("Gradle start script not found. Supply its name with --launcher.")

    for line in launcher.read_text().splitlines():
        if line.startswith("CLASSPATH=") and "$APP_HOME/" in line:
            classpath = shlex.split(line.removeprefix("CLASSPATH="))[0].replace("$APP_HOME/", str(installation) + "/")
            break
    else:
        parser.error(f"{launcher.name} does not declare an explicit Gradle distribution classpath.")

    os.execvp(java, [java, "-cp", classpath, "io.github.darkryh.katalyst.di.aot.AotDiscoveryCheck", *args.packages])


if __name__ == "__main__":
    sys.exit(main())

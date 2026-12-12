"""Start the installed app through its own main and require a database-backed HTTP response."""

import os
from pathlib import Path
import signal
import subprocess
import sys
import time
from urllib.error import URLError
from urllib.request import urlopen

PORT = 29143
URL = f"http://127.0.0.1:{PORT}/smoke"


def responds():
    try:
        with urlopen(URL, timeout=2) as response:
            return response.status == 200 and b"smoke-widget" in response.read()
    except (URLError, OSError):
        return False


def main():
    root = Path(__file__).resolve().parent
    if responds():
        sys.exit(f"ERROR: another application already answers on port {PORT}")
    log_path = root / "build" / "boot.log"
    with log_path.open("w") as log:
        app = subprocess.Popen(
            [root / "build/install/consumer-smoke/bin/consumer-smoke"],
            env={**os.environ, "SERVER_HOST": "127.0.0.1", "SERVER_PORT": str(PORT)},
            stdout=log, stderr=subprocess.STDOUT, start_new_session=True,
        )
        try:
            deadline = time.monotonic() + 60
            while not responds():
                if app.poll() is not None:
                    sys.exit(f"ERROR: the application exited with status {app.returncode}. See {log_path}")
                if time.monotonic() > deadline:
                    sys.exit(f"ERROR: no response from {URL} within 60 seconds. See {log_path}")
                time.sleep(0.25)
            if app.poll() is not None:
                sys.exit(f"ERROR: the application exited with status {app.returncode}. See {log_path}")
            print(f"HTTP 200 {URL}")
        finally:
            if app.poll() is None:
                os.killpg(app.pid, signal.SIGTERM)
                try:
                    app.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    os.killpg(app.pid, signal.SIGKILL)
                    app.wait()


if __name__ == "__main__":
    main()

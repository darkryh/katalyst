"""Exercise serialization, database writes and reads in each fresh smoke process."""
import json
import os
import urllib.request


def fetch(path):
    with urllib.request.urlopen(os.environ["KATALYST_BASE_URL"] + path, timeout=10) as response:
        return json.load(response)


if fetch("/ping")["name"] != "pong":
    raise RuntimeError("Unexpected ping payload")
if not any(row["name"] == "smoke-widget" for row in fetch("/smoke")):
    raise RuntimeError("Missing persisted widget")
if not fetch("/rich"):
    raise RuntimeError("Missing rich response")

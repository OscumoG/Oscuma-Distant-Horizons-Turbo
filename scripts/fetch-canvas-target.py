#!/usr/bin/env python3
"""Use Canvas's documented API for the pinned build, or label a pinned reconstruction."""
import argparse
import hashlib
import json
import pathlib
import urllib.parse
import urllib.request
import zipfile

BUILD = 1045
CHANNEL = "26.3"
REVISION = "8f1bc5c1636ddb048b36061ff4a83759256bd1e2"
API = "https://canvasmc.io/api/v2/builds/all?project=canvas&channel=26.3"


def identity(directory, source):
    jar = directory / "canvas.jar"
    with zipfile.ZipFile(jar) as archive:
        if "META-INF/MANIFEST.MF" not in archive.namelist():
            raise ValueError("Downloaded artifact is not a server JAR")
    with jar.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    report = dict(source=source, revision=REVISION, channel=CHANNEL, sha256=digest,
                  official_build=BUILD if source == "official" else None,
                  expected_runtime=f"26.3-1045-8f1bc5c" if source == "official" else "26.3-DEV-8f1bc5c")
    (directory / "identity.json").write_text(json.dumps(report, sort_keys=True) + "\n")
    print(json.dumps(report, sort_keys=True))


def fetch(directory):
    # Do not select "latest": OscumaCraft uses this exact historical revision.
    with urllib.request.urlopen(API, timeout=30) as response:
        builds = json.loads(response.read(16*1024*1024 + 1))
    matches = [item for item in builds if item.get("buildNumber") == BUILD and item.get("channelVersion") == CHANNEL]
    if len(matches) != 1:
        raise ValueError("Official API did not return exactly Canvas 1045 on channel 26.3")
    item = matches[0]
    commits = item.get("commits") or [item.get("commit") or {}]
    first = str(commits[0].get("hash", ""))
    if len(first) < 7 or not REVISION.startswith(first):
        raise ValueError("Official build revision does not match the pinned commit")
    url = item["downloadUrl"]
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme != "https" or parsed.netloc != "jenkins.canvasmc.io" or not parsed.path.startswith("/job/Canvas/1045/artifact/"):
        raise ValueError("Unexpected official artifact URL")
    temporary = directory / "canvas.download"
    try:
        with urllib.request.urlopen(url, timeout=45) as response, temporary.open("wb") as out:
            if urllib.parse.urlparse(response.geturl()).scheme != "https":
                raise ValueError("Artifact download redirected outside HTTPS")
            total = 0
            while block := response.read(1024*1024):
                total += len(block)
                if total > 300*1024*1024:
                    raise ValueError("Official Canvas artifact exceeds size bound")
                out.write(block)
        temporary.replace(directory / "canvas.jar")
        identity(directory, "official")
    finally:
        temporary.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=pathlib.Path)
    parser.add_argument("--reconstructed", action="store_true")
    a = parser.parse_args()
    a.directory.mkdir(parents=True, exist_ok=True)
    if a.reconstructed:
        identity(a.directory, "reconstructed")
    else:
        try:
            fetch(a.directory)
        except Exception as error:
            (a.directory / "canvas.jar").unlink(missing_ok=True)
            print(f"Official Canvas 1045 artifact unavailable: {error}. Pinned source reconstruction required.")
            raise SystemExit(1)


if __name__ == "__main__":
    main()

#!/usr/bin/env python3

import argparse
import hashlib
import json
import os
from pathlib import Path
import plistlib
import re
import tempfile
import zipfile

MAX_MAC = 256 * 1024 * 1024
MAX_MANIFEST = 8 * 1024


CHANNELS = {"Penbrim.apk": ("Penbrim.app", "Penbrim-Mac.zip")}


def mac_entry(archive, bundle="Penbrim.app", name="Penbrim-Mac.zip", channel="public"):
    archive = Path(archive)
    if not 0 < archive.stat().st_size <= MAX_MAC:
        raise ValueError("Mac zip exceeds the 256 MiB limit or is empty")
    with zipfile.ZipFile(archive) as zipped:
        tops = {i.filename.split("/", 1)[0] for i in zipped.infolist()} - {"__MACOSX"}
        entries = [i for i in zipped.infolist() if i.filename == bundle + "/Contents/Info.plist"]
        if tops != {bundle} or len(entries) != 1 or entries[0].file_size > 1024 * 1024:
            raise ValueError("Expected one " + bundle + "/Contents/Info.plist and nothing else at the top")
        info = plistlib.loads(zipped.read(entries[0]))
    if (info.get("PenbrimPersonal") is True) != (channel == "personal"):
        raise ValueError("Mac and Android update channels differ")
    build = info.get("CFBundleVersion")
    version = info.get("CFBundleShortVersionString")
    if (info.get("CFBundleIdentifier") != "kr.penbrim.mac" or not isinstance(build, str)
            or not re.fullmatch(r"[0-9]{1,18}", build) or int(build) <= 0
            or not isinstance(version, str) or not re.fullmatch(r"[A-Za-z0-9._+\-]{1,50}", version)):
        raise ValueError("Wrong Mac bundle id, build or version")
    digest = hashlib.sha256()
    size = 0
    with archive.open("rb") as stream:
        for chunk in iter(lambda: stream.read(64 * 1024), b""):
            size += len(chunk)
            if size > MAX_MAC:
                raise ValueError("Mac zip exceeds the 256 MiB limit")
            digest.update(chunk)
    return dict(bundleId="kr.penbrim.mac", build=int(build), version=version,
                size=size, sha256=digest.hexdigest(), file=name)


def add_mac(manifest, archive):
    manifest = Path(manifest)
    if manifest.stat().st_size > MAX_MANIFEST:
        raise ValueError("Release manifest exceeds the tablet's 8 KiB limit")
    root = json.loads(manifest.read_text())
    if not isinstance(root, dict) or root.get("packageName") != "kr.penbrim.tablet" or root.get("file") not in CHANNELS:
        raise ValueError("Expected the Penbrim update manifest")
    bundle, name = CHANNELS[root["file"]]
    if Path(archive).name != name:
        raise ValueError("The zip for this manifest must be named " + name)
    root["mac"] = mac_entry(archive, bundle, name, root.get("channel", "public"))
    encoded = json.dumps(root, sort_keys=True, indent=2) + "\n"
    if len(encoded.encode()) > MAX_MANIFEST:
        raise ValueError("Combined release manifest exceeds the tablet's 8 KiB limit")
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(mode="w", dir=manifest.parent, prefix=".mac-update-", delete=False) as output:
            temporary = Path(output.name)
            output.write(encoded)
            output.flush()
            os.fsync(output.fileno())
        temporary.replace(manifest)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("mac_zip", type=Path)
    args = parser.parse_args()
    try:
        add_mac(args.manifest, args.mac_zip)
    except (ValueError, OSError, KeyError, zipfile.BadZipFile, plistlib.InvalidFileException) as error:
        parser.exit(1, f"Mac release metadata failed: {error}\n")


if __name__ == "__main__":
    main()

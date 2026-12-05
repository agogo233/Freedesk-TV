#!/usr/bin/env python3
"""Generate an HTTPS update feed from built APKs, rechecking bytes and Android signing identity."""
import argparse
import hashlib
import json
import re
import subprocess
import urllib.parse
import zipfile
from pathlib import Path


def checked_base(value):
    url = urllib.parse.urlsplit(value)
    if url.scheme != "https" or not url.hostname or url.username or url.password or url.query or url.fragment:
        raise ValueError("base URL must be HTTPS without credentials, query or fragment")
    return value.rstrip("/") + "/"


def generate(manifest, apk_dir, base_url, channel, aapt, apksigner, notes=""):
    if channel not in ("stable", "test"):
        raise ValueError("unknown channel")
    base = checked_base(base_url)
    commit = manifest["sourceCommit"]
    if not re.fullmatch("[0-9a-f]{40}", commit):
        raise ValueError("missing source commit")
    releases = {}
    for artifact in manifest["artifacts"]:
        name = artifact["file"]
        if Path(name).name != name or not name.endswith(".apk"):
            raise ValueError("invalid APK basename")
        apk = apk_dir / name
        data = apk.read_bytes()
        digest = hashlib.sha256(data).hexdigest()
        if len(data) != artifact["bytes"] or digest != artifact["sha256"]:
            raise ValueError("APK bytes differ from build manifest: " + name)
        badging = subprocess.check_output([str(aapt), "dump", "badging", str(apk)], text=True)
        identity = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging)
        sdk = re.search(r"sdkVersion:'(\d+)'", badging)
        if not identity or not sdk:
            raise ValueError("APK package metadata missing")
        package, code, version = identity.groups()
        signature = subprocess.check_output([str(apksigner), "verify", "--print-certs", str(apk)], text=True)
        signers = sorted(re.findall(r"Signer #\d+ certificate SHA-256 digest: ([a-f0-9]{64})", signature))
        if not signers or artifact["certificateSha256"] not in signers:
            raise ValueError("APK signer differs from build manifest")
        with zipfile.ZipFile(apk) as archive:
            abis = {name.split("/")[1] for name in archive.namelist() if name.startswith("lib/") and name.endswith(".so")}
            if abis != {artifact["abi"]}:
                raise ValueError("APK ABI differs from build manifest")
            if not any(commit.encode() in archive.read(name) for name in archive.namelist() if re.fullmatch(r"classes\d*\.dex", name)):
                raise ValueError("APK source commit is not bound")
        key = (package, int(code), version, int(sdk.group(1)), tuple(signers))
        entry = releases.setdefault(key, dict(channel=channel, packageName=package, versionCode=int(code), versionName=version,
            minSdk=int(sdk.group(1)), sourceCommit=commit, signers=signers, notes=notes[:4000], assets=[]))
        if any(asset["abi"] == artifact["abi"] for asset in entry["assets"]):
            raise ValueError("duplicate ABI")
        entry["assets"].append(dict(abi=artifact["abi"], url=urllib.parse.urljoin(base, urllib.parse.quote(name)), sha256=digest, bytes=len(data)))
    return dict(schema=1, releases=list(releases.values()))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--apk-dir", type=Path, required=True)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--channel", choices=["stable", "test"], required=True)
    parser.add_argument("--aapt", type=Path, required=True)
    parser.add_argument("--apksigner", type=Path, required=True)
    parser.add_argument("--notes-file", type=Path)
    parser.add_argument("--previous", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    manifest = json.loads(args.manifest.read_text())
    feed = generate(manifest, args.apk_dir, args.base_url, args.channel, args.aapt, args.apksigner,
        args.notes_file.read_text() if args.notes_file else "")
    if args.previous:
        previous = json.loads(args.previous.read_text())
        if previous.get("schema") != 1 or not isinstance(previous.get("releases"), list):
            raise ValueError("invalid previous feed")
        identities = {(r["channel"], r["packageName"], r["versionCode"]) for r in feed["releases"]}
        feed["releases"].extend(r for r in previous["releases"] if (r["channel"], r["packageName"], r["versionCode"]) not in identities)
        feed["releases"] = sorted(feed["releases"], key=lambda r: r["versionCode"], reverse=True)[:40]
    args.output.parent.mkdir(parents=True, exist_ok=True)
    temporary = args.output.with_suffix(args.output.suffix + ".tmp")
    temporary.write_text(json.dumps(feed, ensure_ascii=False, indent=2) + "\n")
    temporary.replace(args.output)
    print("Verified update feed written:", args.output)


if __name__ == "__main__":
    main()

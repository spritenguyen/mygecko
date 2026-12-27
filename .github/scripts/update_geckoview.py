#!/usr/bin/env python3
"""
Checks Mozilla's official Maven repository for the latest stable GeckoView release,
updates gradle/libs.versions.toml, and bumps versionCode/versionName in app/build.gradle.kts.
"""

import os
import re
import sys
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path

ARM64_METADATA_URL = (
    "https://maven.mozilla.org/maven2/org/mozilla/geckoview/"
    "geckoview-arm64-v8a/maven-metadata.xml"
)
UNIVERSAL_METADATA_URL = (
    "https://maven.mozilla.org/maven2/org/mozilla/geckoview/"
    "geckoview/maven-metadata.xml"
)
STABLE_VERSION_RE = re.compile(r"^(\d+)\.(\d+)\.(\d+)$")

LIBS_TOML_PATH = Path("gradle/libs.versions.toml")
APP_GRADLE_PATH = Path("app/build.gradle.kts")


def fetch_stable_versions(url: str) -> set[str]:
    req = urllib.request.Request(url, headers={"User-Agent": "NDB-Browser-CI/1.0"})
    with urllib.request.urlopen(req, timeout=30) as resp:
        xml_bytes = resp.read()

    root = ET.fromstring(xml_bytes)
    versions: set[str] = set()
    for node in root.findall("./versioning/versions/version"):
        text = (node.text or "").strip()
        if STABLE_VERSION_RE.match(text):
            versions.add(text)

    release_node = root.find("./versioning/release")
    if release_node is not None and release_node.text:
        rel = release_node.text.strip()
        if STABLE_VERSION_RE.match(rel):
            versions.add(rel)

    return versions


def version_key(version: str) -> tuple[int, int, int]:
    match = STABLE_VERSION_RE.match(version)
    if not match:
        return (0, 0, 0)
    return (int(match.group(1)), int(match.group(2)), int(match.group(3)))


def write_github_output(values: dict[str, str]) -> None:
    output_path = os.environ.get("GITHUB_OUTPUT")
    if not output_path:
        for k, v in values.items():
            print(f"{k}={v}")
        return
    with open(output_path, "a", encoding="utf-8") as fh:
        for k, v in values.items():
            fh.write(f"{k}={v}\n")


def main() -> int:
    toml_text = LIBS_TOML_PATH.read_text(encoding="utf-8")
    current_match = re.search(r'^(geckoview\s*=\s*")([^"]+)(")', toml_text, re.MULTILINE)
    if not current_match:
        print("Error: Could not find geckoview version in gradle/libs.versions.toml", file=sys.stderr)
        return 1

    current_version = current_match.group(2).strip()
    print(f"Current GeckoView version: {current_version}")

    arm64_versions = fetch_stable_versions(ARM64_METADATA_URL)
    universal_versions = fetch_stable_versions(UNIVERSAL_METADATA_URL)
    common_stable = arm64_versions & universal_versions

    if not common_stable:
        print("Warning: No common stable GeckoView versions found across arm64 and universal repos.")
        write_github_output({"updated": "false"})
        return 0

    latest_version = max(common_stable, key=version_key)
    print(f"Latest stable GeckoView version: {latest_version}")

    if version_key(latest_version) <= version_key(current_version):
        print("GeckoView is already up to date.")
        write_github_output({
            "updated": "false",
            "old_version": current_version,
            "new_version": current_version,
        })
        return 0

    # Update gradle/libs.versions.toml
    updated_toml = re.sub(
        r'^(geckoview\s*=\s*")[^"]+(")',
        rf"\g<1>{latest_version}\g<2>",
        toml_text,
        count=1,
        flags=re.MULTILINE,
    )
    LIBS_TOML_PATH.write_text(updated_toml, encoding="utf-8")

    # Bump versionCode and versionName in app/build.gradle.kts
    gradle_text = APP_GRADLE_PATH.read_text(encoding="utf-8")
    vc_match = re.search(r"(\bversionCode\s*=\s*)(\d+)", gradle_text)
    vn_match = re.search(r'(\bversionName\s*=\s*")(\d+)\.(\d+)\.(\d+)(")', gradle_text)

    new_vc = "1"
    new_vn = "1.0.1"
    if vc_match:
        new_vc = str(int(vc_match.group(2)) + 1)
        gradle_text = re.sub(
            r"(\bversionCode\s*=\s*)\d+",
            rf"\g<1>{new_vc}",
            gradle_text,
            count=1,
        )
    if vn_match:
        major, minor, patch = int(vn_match.group(2)), int(vn_match.group(3)), int(vn_match.group(4))
        new_vn = f"{major}.{minor}.{patch + 1}"
        gradle_text = re.sub(
            r'(\bversionName\s*=\s*")\d+\.\d+\.\d+(")',
            rf"\g<1>{new_vn}\g<2>",
            gradle_text,
            count=1,
        )

    APP_GRADLE_PATH.write_text(gradle_text, encoding="utf-8")

    print(f"Updated GeckoView {current_version} -> {latest_version} (app v{new_vn}, code {new_vc})")
    write_github_output({
        "updated": "true",
        "old_version": current_version,
        "new_version": latest_version,
        "new_version_code": new_vc,
        "new_version_name": new_vn,
    })
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

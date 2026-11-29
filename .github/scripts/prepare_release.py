#!/usr/bin/env python3
"""Validate a release tag and collect prebuilt, reusable release artifacts."""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import sys
import tempfile
from typing import Sequence
import xml.etree.ElementTree as ET


class ReleaseError(ValueError):
    """A release input is missing, ambiguous, or inconsistent."""


VERSION_PATTERN = re.compile(
    r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)"
    r"(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?"
)


def validate_tag(repo_root: Path, tag: str) -> str:
    """Return the release version, requiring an exact v<SemVer> tag match."""
    if not tag.startswith("v"):
        raise ReleaseError("tag must use vX.Y.Z or vX.Y.Z-prerelease")
    version = tag[1:]
    match = VERSION_PATTERN.fullmatch(version)
    if match is None:
        raise ReleaseError("tag must use vX.Y.Z or vX.Y.Z-prerelease (no build metadata)")
    prerelease = match.group(4)
    if prerelease and any(
        part.isascii() and part.isdigit() and len(part) > 1 and part.startswith("0")
        for part in prerelease.split(".")
    ):
        raise ReleaseError("numeric prerelease identifiers must not have leading zeroes")
    declared_version = (repo_root / "VERSION").read_text(encoding="utf-8").strip()
    if declared_version != version:
        raise ReleaseError(f"tag version {version!r} does not match VERSION {declared_version!r}")
    return version


def _single_artifact(repo_root: Path, directory: str, pattern: str, expected: str | None = None) -> Path:
    folder = repo_root / directory
    candidates = sorted(folder.glob(pattern))
    if len(candidates) != 1:
        names = ", ".join(path.name for path in candidates) or "none"
        raise ReleaseError(f"expected exactly one {directory}/{pattern}; found {len(candidates)} ({names})")
    artifact = candidates[0]
    if expected is not None and artifact.name != expected:
        raise ReleaseError(f"expected {directory}/{expected}; found {artifact.name}")
    if artifact.is_symlink() or not artifact.is_file() or artifact.stat().st_size == 0:
        raise ReleaseError(f"artifact must be a nonempty regular file: {artifact}")
    return artifact


def _validate_publication(pom: Path, metadata: Path, artifact_id: str, version: str) -> None:
    try:
        project = ET.parse(pom).getroot()
        actual_artifact = project.findtext("{*}artifactId")
        actual_version = project.findtext("{*}version")
    except ET.ParseError as error:
        raise ReleaseError(f"invalid publication POM {pom}: {error}") from error
    if (actual_artifact, actual_version) != (artifact_id, version):
        raise ReleaseError(
            f"publication POM {pom} must identify {artifact_id}:{version}; "
            f"found {actual_artifact}:{actual_version}"
        )
    try:
        document = json.loads(metadata.read_text(encoding="utf-8"))
        component = document.get("component", {}) if isinstance(document, dict) else {}
        if not isinstance(component, dict):
            component = {}
    except json.JSONDecodeError as error:
        raise ReleaseError(f"invalid Gradle metadata {metadata}: {error}") from error
    if (component.get("module"), component.get("version")) != (artifact_id, version):
        raise ReleaseError(f"Gradle metadata {metadata} must identify {artifact_id}:{version}")


def _release_artifacts(repo_root: Path, version: str) -> list[tuple[Path, str]]:
    android_pom = _single_artifact(repo_root, "hotupdate/build/publications/release", "pom-*.xml", "pom-default.xml")
    android_module = _single_artifact(repo_root, "hotupdate/build/publications/release", "module*.json", "module.json")
    plugin_pom = _single_artifact(repo_root, "build-logic/build/publications/pluginMaven", "pom-*.xml", "pom-default.xml")
    plugin_module = _single_artifact(repo_root, "build-logic/build/publications/pluginMaven", "module*.json", "module.json")
    _validate_publication(android_pom, android_module, "hotupdate", version)
    _validate_publication(plugin_pom, plugin_module, "hotfix-gradle-plugin", version)

    return [
        (_single_artifact(repo_root, "hotupdate/build/outputs/aar", "*-release.aar", "hotupdate-release.aar"),
         f"hotupdate-{version}.aar"),
        (_single_artifact(repo_root, "hotupdate/build/intermediates/source_jar/release", "*-sources.jar", "release-sources.jar"),
         f"hotupdate-{version}-sources.jar"),
        (android_pom, f"hotupdate-{version}.pom"),
        (android_module, f"hotupdate-{version}.module"),
        (_single_artifact(repo_root, "build-logic/build/libs", "build-logic-*.jar", f"build-logic-{version}.jar"),
         f"hotfix-gradle-plugin-{version}.jar"),
        (plugin_pom, f"hotfix-gradle-plugin-{version}.pom"),
        (plugin_module, f"hotfix-gradle-plugin-{version}.module"),
        (_single_artifact(repo_root, "autopatch/build/distributions", "autopatch-*.zip", f"autopatch-{version}.zip"),
         f"autopatch-{version}.zip"),
    ]


def collect_release(repo_root: Path, tag: str, output_dir: Path) -> list[Path]:
    """Copy all eight release artifacts and a checksum manifest into a fresh directory."""
    version = validate_tag(repo_root, tag)
    artifacts = _release_artifacts(repo_root, version)
    if output_dir.is_symlink():
        raise ReleaseError("output directory must not be a symlink")
    output_dir = output_dir.resolve()
    if output_dir.exists() and (not output_dir.is_dir() or any(output_dir.iterdir())):
        raise ReleaseError(f"output directory must be absent or empty: {output_dir}")
    output_dir.parent.mkdir(parents=True, exist_ok=True)
    staging = Path(tempfile.mkdtemp(prefix=f".{output_dir.name}-", dir=output_dir.parent))
    try:
        checksums = []
        for source, name in sorted(artifacts, key=lambda item: item[1]):
            destination = staging / name
            shutil.copyfile(source, destination)
            digest = hashlib.sha256()
            with destination.open("rb") as stream:
                for block in iter(lambda: stream.read(1024 * 1024), b""):
                    digest.update(block)
            checksums.append(f"{digest.hexdigest()}  {name}\n")
        (staging / "SHA256SUMS").write_text("".join(checksums), encoding="utf-8", newline="\n")
        if output_dir.exists():
            # rmdir refuses to remove anything if another writer has added files meanwhile.
            output_dir.rmdir()
        staging.replace(output_dir)
    finally:
        if staging.exists():
            shutil.rmtree(staging)
    return [output_dir / name for _, name in artifacts] + [output_dir / "SHA256SUMS"]


def main(argv: Sequence[str] | None = None, *, repo_root: Path | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    validate = commands.add_parser("validate", help="check v<version> against root VERSION")
    validate.add_argument("tag")
    collect = commands.add_parser("collect", help="collect prebuilt artifacts and SHA256SUMS")
    collect.add_argument("tag")
    collect.add_argument("output_dir", type=Path)
    args = parser.parse_args(argv)
    root = repo_root if repo_root is not None else Path(__file__).resolve().parents[2]
    try:
        if args.command == "validate":
            print(validate_tag(root, args.tag))
        else:
            paths = collect_release(root, args.tag, args.output_dir)
            print(f"Collected {len(paths) - 1} artifacts and SHA256SUMS in {paths[0].parent}")
    except (ReleaseError, OSError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

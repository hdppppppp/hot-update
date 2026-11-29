"""Exercise release validation and collection using disposable build outputs."""

import contextlib
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import prepare_release


class ReleaseTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="release tests ")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name) / "repository with spaces"
        self.root.mkdir()
        self.write("VERSION", b"1.2.3\n")
        self.output = Path(self.temporary.name) / "release assets"

    def write(self, relative, content):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(content)
        return path

    def fixtures(self, version="1.2.3"):
        self.write("VERSION", f"{version}\n".encode())
        assets = {
            "hotupdate/build/outputs/aar/hotupdate-release.aar": b"android aar\x00\xff",
            "hotupdate/build/intermediates/source_jar/release/release-sources.jar": b"android sources",
            f"build-logic/build/libs/build-logic-{version}.jar": b"plugin jar",
            f"autopatch/build/distributions/autopatch-{version}.zip": b"autopatch distribution",
        }
        for folder, artifact in (
            ("hotupdate/build/publications/release", "hotupdate"),
            ("build-logic/build/publications/pluginMaven", "hotfix-gradle-plugin"),
        ):
            assets[f"{folder}/pom-default.xml"] = (
                '<project xmlns="http://maven.apache.org/POM/4.0.0">'
                f"<artifactId>{artifact}</artifactId><version>{version}</version></project>"
            ).encode()
            assets[f"{folder}/module.json"] = json.dumps({
                "component": {"module": artifact, "version": version},
            }).encode()
        for relative, content in assets.items():
            self.write(relative, content)
        return assets

    def test_valid_tag_and_prerelease(self):
        for version in ("0.0.0", "1.2.3", "10.20.30-rc.1", "1.2.3-alpha-beta.0", "1.2.3-0A"):
            with self.subTest(version=version):
                self.write("VERSION", f"{version}\r\n".encode())
                self.assertEqual(prepare_release.validate_tag(self.root, f"v{version}"), version)

    def test_invalid_tags(self):
        for tag in (
            "1.2.3", "refs/tags/v1.2.3", "v1.2", "v01.2.3", "v1.02.3", "v1.2.03",
            "v1.2.3-", "v1.2.3-rc..1", "v1.2.3-rc.01", "v1.2.3+build.1",
            "v1.2.3-测试", "v1.2.3\n", "v1.2.3-rc_1",
        ):
            with self.subTest(tag=tag), self.assertRaises(prepare_release.ReleaseError):
                prepare_release.validate_tag(self.root, tag)

    def test_tag_must_match_version(self):
        with self.assertRaisesRegex(prepare_release.ReleaseError, "does not match VERSION"):
            prepare_release.validate_tag(self.root, "v1.2.4")

    def test_collect_only_reusable_artifacts_with_correct_checksums(self):
        assets = self.fixtures()
        for relative in (
            "patch/build/outputs/patch.apk", "hotupdate/build/outputs/aar/hotupdate-debug.aar",
            "hotupdate-node/taotao-hotupdate-node-1.2.3.tgz",
            "build-logic/build/publications/hotfixInstrumentationPluginMarkerMaven/pom-default.xml",
        ):
            self.write(relative, b"must not be released")
        paths = prepare_release.collect_release(self.root, "v1.2.3", self.output)
        expected = {
            "hotupdate-1.2.3.aar", "hotupdate-1.2.3-sources.jar", "hotupdate-1.2.3.pom",
            "hotupdate-1.2.3.module", "hotfix-gradle-plugin-1.2.3.jar",
            "hotfix-gradle-plugin-1.2.3.pom", "hotfix-gradle-plugin-1.2.3.module",
            "autopatch-1.2.3.zip", "SHA256SUMS",
        }
        self.assertEqual({path.name for path in paths}, expected)
        self.assertEqual({path.name for path in self.output.iterdir()}, expected)
        self.assertEqual((self.output / "hotupdate-1.2.3.aar").read_bytes(), b"android aar\x00\xff")
        self.assertEqual((self.output / "autopatch-1.2.3.zip").read_bytes(), b"autopatch distribution")
        self.assertEqual(sorted(path.read_bytes() for path in paths if path.name != "SHA256SUMS"), sorted(assets.values()))
        lines = (self.output / "SHA256SUMS").read_text().splitlines()
        self.assertEqual(len(lines), 8)
        self.assertEqual([line.split("  ")[1] for line in lines], sorted(expected - {"SHA256SUMS"}))
        for line in lines:
            digest, name = line.split("  ")
            self.assertEqual(digest, hashlib.sha256((self.output / name).read_bytes()).hexdigest())
        self.assertNotIn(b"\r", (self.output / "SHA256SUMS").read_bytes())

    def test_collect_prerelease_and_existing_empty_output(self):
        self.fixtures("2.0.0-rc.1")
        self.output.mkdir()
        paths = prepare_release.collect_release(self.root, "v2.0.0-rc.1", self.output)
        self.assertEqual(len(paths), 9)
        self.assertTrue((self.output / "hotfix-gradle-plugin-2.0.0-rc.1.jar").is_file())

    def test_every_required_artifact_is_mandatory_without_partial_output(self):
        assets = self.fixtures()
        for relative, content in assets.items():
            with self.subTest(relative=relative):
                (self.root / relative).unlink()
                try:
                    with self.assertRaises(prepare_release.ReleaseError):
                        prepare_release.collect_release(self.root, "v1.2.3", self.output)
                    self.assertFalse(self.output.exists())
                finally:
                    self.write(relative, content)

    def test_duplicate_candidates_fail(self):
        self.fixtures()
        for relative in (
            "hotupdate/build/outputs/aar/old-release.aar",
            "hotupdate/build/intermediates/source_jar/release/old-sources.jar",
            "hotupdate/build/publications/release/pom-old.xml",
            "hotupdate/build/publications/release/module-old.json",
            "build-logic/build/libs/build-logic-1.0.0.jar",
            "build-logic/build/publications/pluginMaven/pom-old.xml",
            "build-logic/build/publications/pluginMaven/module-old.json",
            "autopatch/build/distributions/autopatch-older.zip",
        ):
            with self.subTest(relative=relative):
                extra = self.write(relative, b"stale build")
                try:
                    with self.assertRaisesRegex(prepare_release.ReleaseError, "found 2"):
                        prepare_release.collect_release(self.root, "v1.2.3", self.output)
                    self.assertFalse(self.output.exists())
                finally:
                    extra.unlink()

    def test_stale_publication_identity_or_version_fails(self):
        assets = self.fixtures()
        for relative in (name for name in assets if name.endswith((".xml", ".json"))):
            for original, replacement in ((b"1.2.3", b"0.9.0"), (b"hotupdate", b"wrong-artifact"), (b"hotfix-gradle-plugin", b"wrong-plugin")):
                if original not in assets[relative]:
                    continue
                with self.subTest(relative=relative, original=original):
                    self.write(relative, assets[relative].replace(original, replacement))
                    try:
                        with self.assertRaises(prepare_release.ReleaseError):
                            prepare_release.collect_release(self.root, "v1.2.3", self.output)
                        self.assertFalse(self.output.exists())
                    finally:
                        self.write(relative, assets[relative])

    def test_invalid_metadata_and_empty_artifact_fail(self):
        assets = self.fixtures()
        invalid = {
            "hotupdate/build/publications/release/pom-default.xml": b"<bad xml",
            "hotupdate/build/publications/release/module.json": b"{bad json",
            "build-logic/build/publications/pluginMaven/module.json": b'{"component": []}',
            "hotupdate/build/outputs/aar/hotupdate-release.aar": b"",
        }
        for relative, content in invalid.items():
            with self.subTest(relative=relative):
                self.write(relative, content)
                try:
                    with self.assertRaises(prepare_release.ReleaseError):
                        prepare_release.collect_release(self.root, "v1.2.3", self.output)
                    self.assertFalse(self.output.exists())
                finally:
                    self.write(relative, assets[relative])

    def test_old_binary_is_not_renamed_as_current_version(self):
        self.fixtures()
        for relative, stale_name in (
            ("build-logic/build/libs/build-logic-1.2.3.jar", "build-logic-1.0.0.jar"),
            ("autopatch/build/distributions/autopatch-1.2.3.zip", "autopatch-0.1.0-SNAPSHOT.zip"),
        ):
            with self.subTest(relative=relative):
                current = self.root / relative
                stale = current.with_name(stale_name)
                current.rename(stale)
                try:
                    with self.assertRaisesRegex(prepare_release.ReleaseError, "expected .*(?:build-logic-1.2.3.jar|autopatch-1.2.3.zip)"):
                        prepare_release.collect_release(self.root, "v1.2.3", self.output)
                finally:
                    stale.rename(current)

    def test_nonempty_output_is_not_modified(self):
        self.fixtures()
        self.output.mkdir()
        sentinel = self.output / "old.asset"
        sentinel.write_bytes(b"preserve")
        with self.assertRaisesRegex(prepare_release.ReleaseError, "absent or empty"):
            prepare_release.collect_release(self.root, "v1.2.3", self.output)
        self.assertEqual(list(self.output.iterdir()), [sentinel])
        self.assertEqual(sentinel.read_bytes(), b"preserve")

    def test_copy_failure_does_not_leave_partial_release(self):
        self.fixtures()
        with mock.patch.object(prepare_release.shutil, "copyfile", side_effect=OSError("copy failed")):
            with self.assertRaisesRegex(OSError, "copy failed"):
                prepare_release.collect_release(self.root, "v1.2.3", self.output)
        self.assertFalse(self.output.exists())
        self.assertEqual(sorted(path.name for path in self.output.parent.iterdir()), [self.root.name])

    def test_cli_validate_and_errors(self):
        output, errors = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(errors):
            self.assertEqual(prepare_release.main(["validate", "v1.2.3"], repo_root=self.root), 0)
            self.assertEqual(prepare_release.main(["validate", "v2.0.0"], repo_root=self.root), 1)
        self.assertEqual(output.getvalue(), "1.2.3\n")
        self.assertIn("does not match VERSION", errors.getvalue())


if __name__ == "__main__":
    unittest.main()

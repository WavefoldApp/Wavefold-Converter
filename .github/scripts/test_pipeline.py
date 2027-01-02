import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from xml.etree import ElementTree
from zipfile import ZipFile

import apk_integrity
import release_policy

ROOT = release_policy.ROOT
ANDROID = "{http://schemas.android.com/apk/res/android}"


class ReleasePolicyTests(unittest.TestCase):
    def test_versions_and_channels(self):
        for tag in ("v0.10-beta", "v0.10-beta.1", "v0.10.1-beta", "v0.1.0-preview.1"):
            release = release_policy.classify(tag)
            self.assertTrue(release.prerelease)
            self.assertEqual(release.branch, "dev")
            self.assertEqual(release.environment, "converter-beta")
            self.assertEqual(release.version, tag[1:])
        for tag in ("v0.10", "v0.10.1", "v2.0.0"):
            release = release_policy.classify(tag)
            self.assertFalse(release.prerelease)
            self.assertEqual(release.branch, "main")
            self.assertEqual(release.environment, "converter-release")

    def test_unsupported_tags_cannot_release(self):
        for tag in ("main", "0.10-beta", "v0", "v0.010-beta", "v0.10.01", "v0.10-beta.0",
                    "v0.10-preview", "v0.10-rc.1", "v0.10-beta;echo", "v0.10-beta\n"):
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                release_policy.classify(tag)

    def test_project_version_exact(self):
        with tempfile.TemporaryDirectory() as temp:
            p = Path(temp) / "build.gradle.kts"
            p.write_text('versionName = "0.10-beta"\nversionCode = 2')
            self.assertEqual(release_policy.project_version(p), ("0.10-beta", 2))
            for source in ('versionName = "0.10-beta"\nversionCode = 0',
                           'versionName = "x"\nversionName = "y"\nversionCode = 1',
                           'versionName = "0.10-beta"\nversionCode = 2147483647'):
                p.write_text(source)
                with self.assertRaises(ValueError):
                    release_policy.project_version(p)

    def test_tag_reachability_and_version_checked_with_real_git(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(release_policy, "ROOT", Path(temp)):
            def git(*args):
                return subprocess.check_output(["git", *args], cwd=temp, stderr=subprocess.DEVNULL,
                                               text=True).strip()
            git("init", "-b", "main")
            git("config", "user.name", "Fixture")
            git("config", "user.email", "fixture@example.invalid")
            git("commit", "--allow-empty", "-m", "main")
            git("update-ref", "refs/remotes/origin/main", "HEAD")
            git("branch", "dev")
            git("checkout", "dev")
            git("commit", "--allow-empty", "-m", "dev")
            sha = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/dev", "HEAD")
            git("tag", "-a", "v0.10-beta", "-m", "beta fixture")
            tag_sha = git("rev-parse", "refs/tags/v0.10-beta")
            git("tag", "v0.10")
            with patch.object(release_policy, "project_version", return_value=("0.10-beta", 2)):
                self.assertEqual(release_policy.verify_tag("v0.10-beta", sha).branch, "dev")
                self.assertNotEqual(tag_sha, sha)
                self.assertEqual(release_policy.verify_tag("v0.10-beta", tag_sha).branch, "dev")
                with self.assertRaises(ValueError):
                    release_policy.verify_tag("v0.10", sha)
                with self.assertRaises(ValueError):
                    release_policy.verify_tag("v0.10-beta", "0" * 40)
            with patch.object(release_policy, "project_version", return_value=("0.10", 2)):
                with self.assertRaises(ValueError):
                    release_policy.verify_tag("v0.10", sha)  # dev-only commit cannot release stable.


class ApkIntegrityTests(unittest.TestCase):
    def test_real_apksigner_formats(self):
        a = "a1" * 32
        b = "b2" * 32
        self.assertEqual(apk_integrity.signer_digests(f"Signer #1 certificate SHA-256 digest: {a}\n"), {a})
        self.assertEqual(apk_integrity.signer_digests(f"V3.0 Signer: certificate SHA-256 digest: {a}\n"), {a})
        self.assertEqual(apk_integrity.signer_digests(
            f"V3.0 Signer #1 certificate SHA-256 digest: {a}\n"
            f"Signer #2 certificate SHA-256 digest: {b}\n"), {a, b})
        self.assertEqual(apk_integrity.normalize_digest(":".join(["A1"] * 32)), a)
        for digest in ("", "garbage", "ab" * 31, "ab"*33):
            with self.assertRaises(ValueError):
                apk_integrity.normalize_digest(digest)

    def fixture(self, path, missing=None, changed=None, extra=False):
        with ZipFile(path, "w") as zip_file:
            for abi in apk_integrity.ABIS:
                if abi == missing:
                    continue
                source = ROOT / "app/src/main/jniLibs" / abi / apk_integrity.LIB
                data = source.read_bytes()
                if abi == changed:
                    data = data[:-1] + bytes([data[-1] ^ 1])
                zip_file.writestr(f"lib/{abi}/{apk_integrity.LIB}", data)
            if extra:
                zip_file.writestr(f"lib/x86/{apk_integrity.LIB}", b"invalid")

    def test_packaged_native_abi_validation(self):
        with tempfile.TemporaryDirectory() as temp:
            p = Path(temp) / "fixture.apk"
            self.fixture(p)
            with ZipFile(p) as archive:
                apk_integrity.verify_native(archive)
            for args in ({"missing": "arm64-v8a"}, {"changed": "x86_64"}, {"extra": True}):
                with self.subTest(args=args):
                    self.fixture(p, **args)
                    with ZipFile(p) as archive, self.assertRaises(ValueError):
                        apk_integrity.verify_native(archive)


class RepositoryPolicyTests(unittest.TestCase):
    def test_local_only_and_private_service(self):
        manifest = ElementTree.parse(ROOT / "app/src/main/AndroidManifest.xml").getroot()
        declared = {p.get(ANDROID + "name") for p in manifest.findall("uses-permission")}
        self.assertEqual(declared, apk_integrity.REQUIRED_PERMISSIONS)
        self.assertFalse(declared & apk_integrity.DENIED_PERMISSIONS)
        application = manifest.find("application")
        self.assertEqual(application.get(ANDROID + "allowBackup"), "false")
        for component in list(application):
            if component.tag in ("service", "provider", "receiver"):
                self.assertEqual(component.get(ANDROID + "exported"), "false",
                                 f"{component.get(ANDROID + 'name')} must not be public")
        service = next((s for s in application.findall("service") if s.get(ANDROID + "name") == ".ConversionService"), None)
        self.assertIsNotNone(service, "Foreground conversion service must exist")
        self.assertEqual(service.get(ANDROID + "exported"), "false")
        self.assertEqual(set(service.get(ANDROID + "foregroundServiceType").split("|")), {"dataSync", "mediaProcessing"})
        self.assertTrue(any((a.get(ANDROID + "name") in (".MainActivity",
                          "app.wavefold.converter.MainActivity") and a.get(ANDROID + "exported") == "true")
                            for a in application.findall("activity")))

    def test_conversion_runs_in_service_not_activity_scope(self):
        source = ROOT / "app/src/main/java/app/wavefold/converter"
        service = (source / "ConversionService.kt").read_text()
        activity = (source / "MainActivity.kt").read_text()
        view_model = (source / "ConverterViewModel.kt").read_text()
        self.assertIn("startForeground(", service)
        self.assertIn("stopForeground(", service)
        self.assertIn("LocalAudioConverter.convert(", service)
        self.assertIn("app.startForegroundService(", view_model)
        self.assertNotIn("LocalAudioConverter.convert(", view_model)
        self.assertNotIn("LocalAudioConverter.convert(", activity)

    def test_exact_permissions_in_packaged_apk(self):
        required = apk_integrity.REQUIRED_PERMISSIONS
        apk_integrity.verify_permissions(required)
        apk_integrity.verify_permissions(required | apk_integrity.ALLOWED_ADDITIONAL_PERMISSIONS)
        for invalid in (set(), required | {"android.permission.READ_MEDIA_AUDIO"},
                        required | {"android.permission.MANAGE_EXTERNAL_STORAGE"},
                        required - {"android.permission.WAKE_LOCK"}):
            with self.assertRaises(ValueError):
                apk_integrity.verify_permissions(invalid)

    def test_updates_are_official_only_and_require_user_install(self):
        path = ROOT / "app/src/main/java/app/wavefold/converter"
        policy = (path / "UpdatePolicy.kt").read_text()
        updater = (path / "AppUpdates.kt").read_text()
        converter = (path / "LocalAudioConverter.kt").read_text()
        self.assertIn("https://api.github.com/repos/", policy)
        self.assertIn("WavefoldApp/Wavefold-Converter", policy)
        self.assertIn("GET_SIGNING_CERTIFICATES", updater)
        self.assertIn("signers(archive)==setOf(UpdatePolicy.CERT)", updater)
        self.assertIn("code(archive)>code(installed)", updater)
        self.assertIn("ACTION_MANAGE_UNKNOWN_APP_SOURCES", updater)
        self.assertIn("ACTION_VIEW", updater)
        self.assertNotIn("HttpURLConnection", converter)
        manifest = ElementTree.parse(ROOT / "app/src/main/AndroidManifest.xml").getroot().find("application")
        self.assertEqual(manifest.get(ANDROID + "usesCleartextTraffic"), "false")
        job = next(x for x in manifest.findall("service") if x.get(ANDROID + "name") == ".UpdateCheckService")
        self.assertEqual(job.get(ANDROID + "permission"), "android.permission.BIND_JOB_SERVICE")
        provider = manifest.find("provider")
        self.assertEqual(provider.get(ANDROID + "authorities"), "${applicationId}.updates")
        self.assertEqual(provider.get(ANDROID + "grantUriPermissions"), "true")

    def test_foundation_ui_and_shared_progress(self):
        source = ROOT / "app/src/main/java/app/wavefold/converter"
        ui = (source / "MainActivity.kt").read_text()
        gradle = (ROOT / "app/build.gradle.kts").read_text()
        self.assertNotIn("androidx.compose.material3", ui)
        self.assertNotIn("androidx.compose.material3", gradle)
        self.assertIn("FloatingNav", ui)
        self.assertIn("animateFloatAsState", ui)
        self.assertIn("progressCache.from(s)", ui)
        self.assertIn("cache.from(snapshot)", (source / "ConversionService.kt").read_text())

    def test_folder_picker_is_independent_of_conversion_and_symbol_has_no_background(self):
        source = ROOT / "app/src/main/java/app/wavefold/converter"
        ui = (source / "MainActivity.kt").read_text()
        self.assertIn("LocalFolderPicker", ui)
        self.assertIn("vm.selectDestination(uri, pickedMode)", ui)
        self.assertNotIn("vm.start(uri, pickedMode)", ui)
        self.assertIn("if (destinations[true] == null) pickFolder(true)", ui)
        self.assertIn("enabled = !s.running", ui)
        self.assertIn("vm.startSelected", ui)
        self.assertIn("R.drawable.ic_wavefold_symbol", ui)
        self.assertNotIn("R.mipmap.ic_converter", ui)
        symbol = ElementTree.parse(ROOT / "app/src/main/res/drawable/ic_wavefold_symbol.xml").getroot()
        self.assertEqual(symbol.tag, "vector")
        self.assertEqual(len(symbol.findall(".//path")), 1)

    def test_all_kotlin_string_references_have_real_base_resources(self):
        base = ROOT / "app/src/main/res/values"
        names = {node.attrib["name"] for xml in base.glob("*.xml")
                 for node in ElementTree.parse(xml).getroot() if node.tag == "string"}
        sources = (ROOT / "app/src/main/java").rglob("*.kt")
        refs = {name for file in sources for name in re.findall(r"R\.string\.(\w+)", file.read_text())}
        self.assertFalse(refs - names, f"Missing base Android strings: {sorted(refs - names)}")

    def test_codec_setup_is_bounded_and_checks_actual_encoders(self):
        workflow = (ROOT / ".github/workflows/pipeline.yml").read_text()
        self.assertIn("timeout-minutes: 5", workflow)
        self.assertIn("command -v ffmpeg", workflow)
        self.assertIn("command -v ffprobe", workflow)
        self.assertIn("libmp3lame[[:space:]]", workflow)
        self.assertIn("flac[[:space:]]", workflow)
        self.assertIn("if ! have_codecs; then", workflow)
        self.assertIn("Acquire::Retries=2", workflow)
        self.assertIn("python3 native/converter/test-fixtures.py", workflow)

    def test_conversion_has_one_destination_picker_and_no_duplicate_queue_shortcut(self):
        ui = (ROOT / "app/src/main/java/app/wavefold/converter/MainActivity.kt").read_text()
        self.assertNotIn("Action(stringResource(R.string.nav_queue)", ui)
        self.assertIn("R.string.destination_local_folder", ui)
        self.assertIn("R.string.destination_change_folder", ui)
        self.assertEqual(ui.count("pickFolder(organize)"), 1)
        self.assertIn("page.showsPrimaryAction(s.running)", ui)
        self.assertIn("selected != null && !s.loading && hasWork && vm.available", ui)

    def test_settings_updates_precedes_about(self):
        ui = (ROOT / "app/src/main/java/app/wavefold/converter/MainActivity.kt").read_text()
        self.assertLess(ui.index('SettingsRow(stringResource(R.string.update_title)'),
                        ui.index('SettingsRow(stringResource(R.string.about_title)'))

    def test_queue_groups_expand_independently_without_affecting_conversion(self):
        ui = (ROOT / "app/src/main/java/app/wavefold/converter/MainActivity.kt").read_text()
        self.assertIn("var queueExpanded by rememberSaveable", ui)
        self.assertIn("var convertedExpanded by rememberSaveable", ui)
        self.assertIn("queueExpanded = !queueExpanded", ui)
        self.assertIn("convertedExpanded = !convertedExpanded", ui)
        self.assertIn("if (expanded) items(tracks, key = { it.localUri })", ui)
        self.assertIn("ExpandableSectionTitle(title, tracks.size", ui)
        self.assertIn("collapse { toggle(); true } else expand { toggle(); true }", ui)

    def test_library_export_is_scoped_to_local_saf_tree(self):
        source = ROOT / "app/src/main/java/app/wavefold/converter"
        output = (source / "LibraryOutput.kt").read_text()
        converter = (source / "LocalAudioConverter.kt").read_text()
        self.assertIn("DocumentsContract.isTreeUri", output)
        self.assertIn("DocumentsContract.buildDocumentUriUsingTree", output)
        self.assertIn("LibraryPathPolicy.artist", output)
        self.assertIn("LibraryPathPolicy.component", output)
        self.assertIn("organizeLibrary", converter)
        self.assertNotIn("Environment.getExternalStorageDirectory", output)

    def test_direct_conversion_and_opt_in_cleanup_are_separate(self):
        source = ROOT / "app/src/main/java/app/wavefold/converter"
        converter = (source / "LocalAudioConverter.kt").read_text()
        output = (source / "LibraryOutput.kt").read_text()
        docs = (source / "LocalDocuments.kt").read_text()
        self.assertIn("cleanupVerifiedFlac: Boolean = false", converter)
        self.assertIn("BatchQueue(File(batchDir", converter)
        self.assertIn("exports.withLock", converter)
        self.assertIn("runEncodingGroup(ready,parallel)", converter)
        self.assertNotIn("DestinationDuplicates", converter)
        self.assertNotIn("scanFolder(", output)
        self.assertIn("check(!sameDocument(original,scoped))", output)
        self.assertIn("documentSize(context,scoped)==0L", output)
        self.assertIn("stamp(context,source) != sourceStamp", docs)
        self.assertIn("stamp(context,copy) != copyStamp", docs)
        self.assertIn("Document.FLAG_SUPPORTS_DELETE", docs)
        self.assertIn("it.uri == source && it.isWritePermission", docs)
        self.assertIn("if(clean)receipt?.let", converter)
        self.assertIn("verifiedHash(context,copy,receipt.copy)!=receipt.digest", docs)

    def test_workflow_pull_requests_cannot_sign_or_publish(self):
        workflow = (ROOT / ".github/workflows/pipeline.yml").read_text()
        jobs = dict(re.findall(r"(?ms)^  ([a-z]+):\n((?:(?!^  [a-z]+:\n).)*)", workflow.split("jobs:\n")[1]))
        self.assertEqual(set(jobs), {"resources", "android", "codec", "tag", "sign", "publish"})
        triggers = workflow.split("jobs:\n")[0]
        self.assertIn("pull_request:\n    branches: [main, dev]", triggers)
        self.assertIn("permissions:\n  contents: read", triggers)
        for name in ("tag", "sign", "publish"):
            self.assertIn("github.event_name == 'push' && startsWith(github.ref, 'refs/tags/v')", jobs[name])
        self.assertIn("needs: [resources, android, codec, tag]", jobs["sign"])
        self.assertIn("needs: [resources, android, codec, tag, sign]", jobs["publish"])
        self.assertIn("environment: ${{ needs.tag.outputs.environment }}", jobs["sign"])
        self.assertIn("contents: write", jobs["publish"])
        self.assertNotIn("contents: write", "".join(jobs[x] for x in jobs if x != "publish"))
        self.assertNotIn("secrets.", "".join(jobs[x] for x in jobs if x != "sign"))
        self.assertIn("testDebugUnitTest", jobs["android"])
        self.assertIn("assembleRelease", jobs["android"])
        self.assertIn("lintRelease", jobs["android"])
        self.assertIn("apk_integrity.py", jobs["android"])
        self.assertIn("test_signing.sh", jobs["android"])

    def test_dependabot_checks_both_supported_ecosystems(self):
        config = (ROOT / ".github/dependabot.yml").read_text()
        self.assertEqual(set(re.findall(r"package-ecosystem: (\S+)", config)), {"gradle", "github-actions"})
        self.assertEqual(config.count("target-branch: dev"), 2)
        self.assertEqual(config.count("interval: weekly"), 2)


if __name__ == "__main__":
    unittest.main()

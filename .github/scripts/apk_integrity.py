#!/usr/bin/env python3
"""Validate actual APK identity, signatures and bundled native converter."""
import argparse
import hashlib
import os
import re
import subprocess
from pathlib import Path
from zipfile import ZipFile

from release_policy import ROOT, project_version

PACKAGE = "app.wavefold.converter"
ABIS = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40), "x86_64": (2, 62)}
LIB = "libwavefoldconvert.so"
REQUIRED_PERMISSIONS = {
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
    "android.permission.FOREGROUND_SERVICE_MEDIA_PROCESSING",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.WAKE_LOCK",
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.RECEIVE_BOOT_COMPLETED",
    "android.permission.REQUEST_INSTALL_PACKAGES",
}
# AndroidX may add this app-scoped signature-protected receiver permission.
ALLOWED_ADDITIONAL_PERMISSIONS = {f"{PACKAGE}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"}
DENIED_PERMISSIONS = {
    "android.permission.MANAGE_EXTERNAL_STORAGE",
    "android.permission.WRITE_EXTERNAL_STORAGE",
    "android.permission.READ_EXTERNAL_STORAGE",
    "android.permission.READ_MEDIA_AUDIO",
}


def build_tools():
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk:
        raise ValueError("ANDROID_HOME or ANDROID_SDK_ROOT is required")
    return Path(sdk) / "build-tools/37.0.0"


def command(*args):
    result = subprocess.run([str(arg) for arg in args], check=True, capture_output=True, text=True)
    return result.stdout


def normalize_digest(digest):
    # Accept colon-delimited keytool fingerprints and apksigner's bare SHA-256.
    if not digest or not re.fullmatch(r"(?:[0-9a-fA-F]{64}|[0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){31})", digest.strip()):
        raise ValueError("Expected a SHA-256 certificate fingerprint")
    return digest.strip().replace(":", "").lower()


def signer_digests(output):
    # Some versions prefix signer details with "V3.0"; support the real format.
    pattern = r"^\s*(?:V[0-9.]+\s+)?Signer(?:\s+#\d+)?\s*:?\s+certificate\s+SHA-256\s+digest:\s*([0-9a-fA-F:]+)\s*$"
    return {normalize_digest(x) for x in re.findall(pattern, output, re.MULTILINE)}


def verify_native(archive):
    files = archive.namelist()
    if len(files) != len(set(files)):
        raise ValueError("Duplicate APK entries")
    if archive.testzip() is not None:
        raise ValueError("Corrupt APK file entry")
    expected_paths = {f"lib/{abi}/{LIB}" for abi in ABIS}
    actual_paths = {name for name in files if name.startswith("lib/") and name.endswith("/" + LIB)}
    if actual_paths != expected_paths:
        raise ValueError("Converter native ABI set mismatch")
    for abi, (elf_class, machine) in ABIS.items():
        path = f"lib/{abi}/{LIB}"
        with archive.open(path) as stream:
            header = stream.read(20)
            if (len(header) != 20 or header[:4] != b"\x7fELF" or header[4] != elf_class or
                    header[5] != 1 or int.from_bytes(header[16:18], "little") != 3 or
                    int.from_bytes(header[18:20], "little") != machine):
                raise ValueError(f"Invalid executable architecture: {abi}")
            # Verify byte-for-byte bundled engine; no placeholder or stale binary.
            native_digest = hashlib.sha256(header)
            for block in iter(lambda: stream.read(256 * 1024), b""):
                native_digest.update(block)
        reference = ROOT / "app/src/main/jniLibs" / abi / LIB
        with reference.open("rb") as f:
            reference_digest = hashlib.file_digest(f, "sha256")
        if native_digest.digest() != reference_digest.digest():
            raise ValueError(f"APK contains unexpected converter engine: {abi}")


def verify_permissions(permissions):
    if REQUIRED_PERMISSIONS - permissions or permissions - (REQUIRED_PERMISSIONS | ALLOWED_ADDITIONAL_PERMISSIONS):
        raise ValueError("APK declares missing or unexpected permissions")
    if DENIED_PERMISSIONS & permissions:
        raise ValueError("APK requests broad storage permissions")


def verify(apk, *, expected_cert=None, release=False, version=None, version_code=None):
    apk = Path(apk)
    tools = build_tools()
    stdout = command(tools / "aapt2", "dump", "badging", apk)
    line = next((line for line in stdout.splitlines() if line.startswith("package:")), "")
    values = dict(re.findall(r"(\w+)='([^']*)'", line))
    expected_version, expected_code = project_version()
    if version is not None and version != expected_version:
        raise ValueError("Requested version does not match the project")
    if version_code is not None and version_code != expected_code:
        raise ValueError("Requested versionCode does not match the project")
    if (values.get("name"), values.get("versionName"), values.get("versionCode")) != (
        PACKAGE, expected_version, str(expected_code)
    ):
        raise ValueError("APK package/version/versionCode mismatch")
    if release and "application-debuggable" in stdout:
        raise ValueError("Release must not be debuggable")
    permissions = set(re.findall(r"^uses-permission(?:-sdk-\d+)?: name='([^']+)'", stdout, re.MULTILINE))
    verify_permissions(permissions)
    if not re.search(r"^launchable-activity: name='app\.wavefold\.converter\.MainActivity'", stdout, re.MULTILINE):
        raise ValueError("MainActivity is not a launcher")
    if not re.search(r"^(?:minSdkVersion|sdkVersion):'26'", stdout, re.MULTILINE):
        raise ValueError("Minimum supported Android version changed")
    with ZipFile(apk) as archive:
        verify_native(archive)
        if not any(Path(name).name.startswith("ic_converter.") and name.startswith("res/") for name in archive.namelist()):
            # AGP can shorten resource names, so fall back to badging's resolved icon.
            if not re.search(r"^application-icon-\d+:'[^']+'", stdout, re.MULTILINE):
                raise ValueError("No packaged launcher icon")
        if not any(name == "classes.dex" for name in archive.namelist()):
            raise ValueError("APK contains no Android app classes")
    # 16 KiB alignment for native libraries; compressed libraries are allowed.
    command(tools / "zipalign", "-c", "-P", "16", "4", apk)
    signature = command(tools / "apksigner", "verify", "--verbose", "--print-certs", apk)
    certificates = signer_digests(signature)
    if not re.search(r"^Number of signers: 1\s*$", signature, re.MULTILINE) or len(certificates) != 1:
        raise ValueError("Expected exactly one signing identity")
    if release:
        if expected_cert is None or certificates != {normalize_digest(expected_cert)}:
            raise ValueError("Release signing identity does not match expected Converter certificate")
    print(f"Verified {apk.name}: {PACKAGE} {expected_version} ({expected_code}); 3 native ABIs, signed APK")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("apk", type=Path)
    parser.add_argument("--release", action="store_true")
    args = parser.parse_args()
    verify(args.apk, expected_cert=os.environ.get("CONVERTER_EXPECTED_CERT_SHA256"), release=args.release)


if __name__ == "__main__":
    main()

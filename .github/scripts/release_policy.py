#!/usr/bin/env python3
"""Converter-only tag/version validation. A branch build cannot publish."""
import argparse
import re
import subprocess
from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
NUMBER = r"(?:0|[1-9][0-9]*)"
TAG = re.compile(
    rf"v(?P<version>{NUMBER}\.{NUMBER}(?:\.{NUMBER})?"
    rf"(?:(?:-beta(?:\.[1-9][0-9]*)?)|(?:-preview\.[1-9][0-9]*))?)"
)


@dataclass(frozen=True)
class Release:
    version: str
    branch: str
    prerelease: bool

    @property
    def environment(self):
        return "converter-beta" if self.prerelease else "converter-release"


def classify(tag: str) -> Release:
    match = TAG.fullmatch(tag)
    if match is None:
        raise ValueError("Expected vX.Y[.Z], vX.Y[.Z]-beta[.N], or vX.Y[.Z]-preview.N")
    version = match["version"]
    prerelease = "-" in version
    return Release(version, "dev" if prerelease else "main", prerelease)


def project_version(path=ROOT / "app/build.gradle.kts"):
    source = path.read_text(encoding="utf-8")
    names = re.findall(r'\bversionName\s*=\s*"([^"]+)"', source)
    codes = re.findall(r'\bversionCode\s*=\s*([0-9]+)\b', source)
    if len(names) != 1 or len(codes) != 1 or not 0 < int(codes[0]) <= 2_100_000_000:
        raise ValueError("Expected exactly one literal versionName and a positive Android versionCode")
    return names[0], int(codes[0])


def verify_tag(tag: str, sha: str):
    release = classify(tag)
    version, _ = project_version()
    if version != release.version:
        raise ValueError(f"Tag {tag} must match the app versionName {version}")
    if not re.fullmatch(r"[0-9a-f]{40}", sha):
        raise ValueError("Expected full event commit SHA")

    def git(*args):
        return subprocess.check_output(["git", *args], cwd=ROOT, stderr=subprocess.PIPE, text=True).strip()

    try:
        commit = git("rev-parse", f"{sha}^{{commit}}")
    except subprocess.CalledProcessError as exc:
        raise ValueError("Event SHA is not a commit or a tag of a commit") from exc
    if git("rev-parse", "HEAD") != commit or git("rev-parse", f"refs/tags/{tag}^{{commit}}") != commit:
        raise ValueError("Checkout/tag does not match event commit")
    branch = f"refs/remotes/origin/{release.branch}"
    if subprocess.run(["git", "merge-base", "--is-ancestor", commit, branch], cwd=ROOT).returncode:
        raise ValueError(f"Tag commit must be in the {release.branch} branch history")
    return release


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("tag")
    parser.add_argument("sha")
    args = parser.parse_args()
    release = verify_tag(args.tag, args.sha)
    # only validated literals can reach GITHUB_OUTPUT.
    print(f"branch={release.branch}")
    print(f"version={release.version}")
    print(f"prerelease={str(release.prerelease).lower()}")
    print(f"environment={release.environment}")
    print("commit=" + subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip())


if __name__ == "__main__":
    main()

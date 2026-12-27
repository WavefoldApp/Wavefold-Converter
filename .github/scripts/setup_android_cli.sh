#!/usr/bin/env bash
# Install only missing, pinned SDK packages. Hosted images often contain most.
set -euo pipefail
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$sdk" || ! -d "$sdk" ]]; then
    echo "::error::GitHub runner Android SDK directory unavailable"
    exit 1
fi
if [[ ! -d "$sdk/licenses" ]]; then
    echo "::error::Preconfigured Android SDK licenses missing"
    exit 1
fi
packages=(
    platforms/android-36 platforms/android-37.0
    build-tools/35.0.0 build-tools/37.0.0
)
probes=(
    platforms/android-36/android.jar platforms/android-37.0/android.jar
    build-tools/35.0.0/aapt2 build-tools/37.0.0/aapt2
)
missing=()
for i in "${!packages[@]}"; do
    if [[ ! -s "$sdk/${probes[$i]}" ]]; then missing+=("${packages[$i]}"); fi
done
if (( ${#missing[@]} )); then
    file="$(mktemp --suffix=.deb "${RUNNER_TEMP:?}/wavefold-converter-android-cli.XXXXXX")"
    trap 'rm -f "$file"' EXIT
    curl --fail --silent --show-error --location --retry 2 \
        'https://dl.google.com/android/cli/latest/debian/pool/main/a/android-cli/android-cli_1.1.17205650_amd64.deb' \
        --output "$file"
    printf '%s  %s\n' '393800a0d3ad1d1620bc7a3a8396a42df35cb8061c89aec6105f71934f28183c' "$file" | sha256sum --check -
    sudo apt-get install --yes "$file"
    android --no-metrics --version
    echo "Installing missing Android SDK packages: ${missing[*]}"
    android --no-metrics --sdk="$sdk" sdk install "${missing[@]}"
else
    echo "All required Android SDK packages are already installed."
fi
for component in "${probes[@]}"; do
    if [[ ! -s "$sdk/$component" ]]; then
        echo "::error::Required SDK component absent or empty: $component"
        exit 1
    fi
done
printf 'ANDROID_HOME=%s\nANDROID_SDK_ROOT=%s\n' "$sdk" "$sdk" >> "$GITHUB_ENV"

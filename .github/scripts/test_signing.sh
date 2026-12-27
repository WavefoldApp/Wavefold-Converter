#!/usr/bin/env bash
# Disposable key used only to test the release pipeline; never uploaded or reused.
set -euo pipefail
umask 077
[[ $# == 1 && -f "$1" ]] || exit 2
script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
tag="$(PYTHONPATH="$script_dir" python3 -c 'from release_policy import project_version; print("v" + project_version()[0])')"
scratch="$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/converter-test-signing.XXXXXXXX")"
trap 'rm -rf -- "$scratch"' EXIT
export CONVERTER_KEY_ALIAS=converter-ci-ephemeral
export CONVERTER_STORE_PASSWORD="$(openssl rand -hex 24)"
export CONVERTER_KEY_PASSWORD="$CONVERTER_STORE_PASSWORD"
keytool -genkeypair -noprompt -keyalg RSA -keysize 2048 -validity 2 \
  -dname 'CN=Converter CI disposable test' \
  -keystore "$scratch/test.p12" -storetype PKCS12 \
  -storepass:env CONVERTER_STORE_PASSWORD -keypass:env CONVERTER_KEY_PASSWORD \
  -alias "$CONVERTER_KEY_ALIAS"
export CONVERTER_EXPECTED_CERT_SHA256="$(keytool -exportcert -keystore "$scratch/test.p12" \
  -storepass:env CONVERTER_STORE_PASSWORD -alias "$CONVERTER_KEY_ALIAS" | sha256sum | cut -d' ' -f1)"
export CONVERTER_SIGNING_KEY="$(base64 -w0 "$scratch/test.p12")"
# A wrong certificate must fail closed, without creating any release package.
if CONVERTER_EXPECTED_CERT_SHA256="$(printf '0%.0s' {1..64})" bash "$script_dir/sign_release.sh" "$tag" "$1" "$scratch/rejected" > "$scratch/rejected.log" 2>&1; then
    echo "::error::Expected an invalid certificate to be rejected"
    exit 1
fi
[[ ! -e "$scratch/rejected" ]]
if ! grep -q "Release signing identity does not match expected Converter certificate" "$scratch/rejected.log"; then
    cat "$scratch/rejected.log"
    echo "::error::Negative signing test failed for the wrong reason"
    exit 1
fi
bash "$script_dir/sign_release.sh" "$tag" "$1" "$scratch/validated"
(cd "$scratch/validated"; sha256sum --check SHA256SUMS)
echo "Signing pipeline accepted the correct disposable certificate and rejected a wrong one"

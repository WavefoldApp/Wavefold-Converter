#!/usr/bin/env bash
# Sign only a version-validated Converter APK. Secrets belong in Converter environments.
set -euo pipefail
umask 077
[[ $# == 3 ]] || { echo "Usage: sign_release.sh TAG input.apk output-directory" >&2; exit 2; }
tag="$1"
input="$2"
output="$3"
for key in CONVERTER_SIGNING_KEY CONVERTER_STORE_PASSWORD CONVERTER_KEY_ALIAS CONVERTER_KEY_PASSWORD CONVERTER_EXPECTED_CERT_SHA256; do
    [[ -n "${!key:-}" ]] || { echo "::error::Missing Converter release configuration: $key"; exit 1; }
done
[[ -f "$input" && ! -e "$output" ]] || { echo "Input missing or output already exists"; exit 1; }
script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
version="$(PYTHONPATH="$script_dir" python3 - "$tag" <<'PY'
import sys
from release_policy import classify, project_version
release = classify(sys.argv[1])
if release.version != project_version()[0]:
    raise ValueError("Tag/version mismatch")
print(release.version)
PY
)"
scratch="$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/converter-signing.XXXXXXXX")"
trap 'rm -rf -- "$scratch"' EXIT
printf '%s' "$CONVERTER_SIGNING_KEY" | base64 --decode > "$scratch/key.keystore"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
tools="$sdk/build-tools/37.0.0"
"$tools/zipalign" -f -P 16 4 "$input" "$scratch/aligned.apk"
filename="Wavefold-Converter-${version}.apk"
"$tools/apksigner" sign \
  --ks "$scratch/key.keystore" \
  --ks-key-alias "$CONVERTER_KEY_ALIAS" \
  --ks-pass env:CONVERTER_STORE_PASSWORD \
  --key-pass env:CONVERTER_KEY_PASSWORD \
  --out "$scratch/$filename" "$scratch/aligned.apk"
python3 "$script_dir/apk_integrity.py" "$scratch/$filename" --release
mkdir -p -- "$output"
cp -- "$scratch/$filename" "$output/"
(cd -- "$output"; sha256sum "$filename" > SHA256SUMS)

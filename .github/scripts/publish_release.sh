#!/usr/bin/env bash
# Executed only after the separately protected signing environment succeeds.
set -euo pipefail
[[ $# == 3 ]] || { echo "Usage: publish_release.sh TAG SHA PRERELEASE" >&2; exit 2; }
tag="$1"
sha="$2"
prerelease="$3"
script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
release_args="$(PYTHONPATH="$script_dir" python3 - "$tag" "$prerelease" <<'PY'
import sys
from release_policy import classify, project_version
release = classify(sys.argv[1])
if release.version != project_version()[0] or str(release.prerelease).lower() != sys.argv[2]:
    raise ValueError("Invalid release policy")
print(release.version)
PY
)"
[[ "$sha" =~ ^[0-9a-f]{40}$ ]] || { echo "Unexpected SHA"; exit 1; }
# Resolve the server's tag (lightweight or annotated) immediately before publishing.
[[ "${GITHUB_REPOSITORY:?}" == WavefoldApp/Wavefold-Converter ]] || { echo "Unexpected repository"; exit 1; }
ref="$(gh api "repos/$GITHUB_REPOSITORY/git/ref/tags/$tag")"
for i in 1 2 3 4 5; do
    type="$(jq -r '.object.type' <<<"$ref")"
    remote_sha="$(jq -r '.object.sha' <<<"$ref")"
    [[ "$remote_sha" =~ ^[0-9a-f]{40}$ ]] || exit 1
    if [[ "$type" == commit ]]; then break; fi
    [[ "$type" == tag ]] || { echo "Tag must target a commit"; exit 1; }
    ref="$(gh api "repos/$GITHUB_REPOSITORY/git/tags/$remote_sha")"
done
[[ "$type" == commit && "$remote_sha" == "$sha" ]] || { echo "Release tag moved"; exit 1; }
file="Wavefold-Converter-${release_args}.apk"
(cd release; [[ -f "$file" && -f SHA256SUMS ]]; sha256sum --check SHA256SUMS)
# No overwrite or replacement; a release that already exists must be reviewed manually.
if gh release view "$tag" --repo "$GITHUB_REPOSITORY" >/dev/null 2>&1; then
    echo "::error::Release $tag already exists; refusing to replace it"
    exit 1
fi
flags=()
if [[ "$prerelease" == true ]]; then
    flags+=(--prerelease --latest=false)
else
    flags+=(--latest=true)
fi
gh release create "$tag" "release/$file" release/SHA256SUMS \
  --repo "$GITHUB_REPOSITORY" --verify-tag --target "$sha" \
  --title "Wavefold Converter $tag" --generate-notes "${flags[@]}"

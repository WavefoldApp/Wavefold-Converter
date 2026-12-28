# CI, dependency updates and releases

Development and preview/beta tags belong to `dev`. Stable releases are reviewed
in `main` before a stable tag is created. The Converter has its own Android
package and signing identity; never reuse the Wavefold player key.

## Automated checks

Pushes to either branch and pull requests targeting either branch run the
same CI pipeline without signing credentials. Checks cover launcher icons,
every locale and its format placeholders, pipeline/release policy, both build
variants' lint and shared unit tests, packaged APK signatures, exact app version,
restricted permissions (network only for updates) and native converter ABIs. The codec job runs synthetic
MP3/FLAC conversions and metadata/artwork preservation fixtures. Every Android
job also tests the real signing path with a newly generated disposable key,
including rejection of a wrong certificate fingerprint. The disposable key
and APK are deleted and never published.

The unsigned release build is generated from the tested revision. Physical
device checks (especially document permission handling, playback of converted
files, notification/background behavior and device-specific performance)
remain necessary before qualifying a release.

Dependabot opens weekly Gradle and GitHub Actions updates against `dev`. Its
configuration belongs on the repository default branch as well; updates
should be reviewed and pass CI before merging. Minor/patch updates are grouped,
while major updates are kept separate.

## Release tags

Examples: `v0.10-beta`, `v0.10-beta.1`, `v0.11-preview.1` for pre-releases,
`v0.10` or `v0.10.1` for stable releases. The tag without the prefix `v`
must exactly match the app's `versionName`; increment `versionCode` for every
installable release. The pipeline requires beta/preview commits to be in the
`dev` history and stable commits to be in `main`. A tag push is the only
event allowed to sign or publish. Wait for all ongoing CI first and only tag a
reviewed revision when publication has been approved.

## Independent signing configuration

In GitHub repository settings, configure environments named `converter-beta`
and `converter-release`, with deployment protection/reviewers where supported.
Restrict deployments to the corresponding release tags. Configure these
**environment secrets**, securely, for each intended channel:

- `CONVERTER_SIGNING_KEY`: base64 of the Converter's own private keystore
- `CONVERTER_STORE_PASSWORD`: keystore password
- `CONVERTER_KEY_ALIAS`: key alias
- `CONVERTER_KEY_PASSWORD`: private key password

Set the environment **variable** `CONVERTER_EXPECTED_CERT_SHA256` to the
fingerprint of the intended signing certificate. Use the same retained
Converter signing identity between channels if one APK must update another.
Do not put credentials, keystores or passwords in Git, release files or chat.
Do not use a test/debug key for releases.

Missing configuration, invalid APK metadata, a signature mismatch, tag/version
mismatch or a failed test blocks publication. No release APK is exposed by the
signing job before validation. A subsequent job receives only the verified
APK and checksums; it independently verifies that the remote tag still points
to the tested commit before creating a GitHub release with generated notes.
Beta/preview releases are marked as prereleases. Existing releases are never
replaced automatically.

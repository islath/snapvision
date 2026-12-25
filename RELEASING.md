# Releasing SnapVision

## CI artifacts versus Releases

Every push to `main` / pull request runs `.github/workflows/ci.yml`:

- tests the gateway on Windows and Ubuntu with Python 3.10/3.12;
- builds the Android debug APK;
- uploads short-lived workflow artifacts (`snapvision-gateway-wheel`, `snapvision-android-debug-apk`, 14 days).

Workflow artifacts are build snapshots for that run. They are not public versioned releases.

## Automated Release

`.github/workflows/release.yml` builds from the tag and publishes directly to GitHub Releases with the job-scoped `GITHUB_TOKEN`. No personal token is stored in repository secrets.

1. Update the appropriate version:
   - gateway: `pyproject.toml` `project.version`;
   - Android: `app/build.gradle.kts` `versionName` and `versionCode`.
2. Commit and push the version change to `main`; wait for CI to pass.
3. Create and push an annotated tag matching the version exactly:

```bash
# Gateway wheel
git tag -a gateway-vX.Y.Z -m "SnapVision Gateway X.Y.Z"
git push origin gateway-vX.Y.Z

# Android debug preview APK
git tag -a android-vA.B.C -m "SnapVision Android A.B.C debug preview"
git push origin android-vA.B.C
```

Tag push triggers the release workflow:

- `gateway-v*`: verifies tag/version, runs tests, builds `snapvision_gateway-X.Y.Z-py3-none-any.whl`, creates `SHA256SUMS.txt`, publishes a normal latest GitHub Release.
- `android-v*`: verifies tag/versionName, builds the debug APK, creates `SHA256SUMS.txt`, publishes a GitHub **pre-release** with the warning that it is debug-signed.
- Both jobs retain their built files as workflow artifacts for 30 days as an audit trail.

The workflow can also be re-run from **Actions → release → Run workflow** with an existing matching tag. It re-uploads (`--clobber`) release assets and regenerates release notes/checksum, useful when rebuilding a draft/prerelease.

## Important limitations

- Do not retag or reuse a released version for different code. The version in the tag must equal the version in `pyproject.toml` or `app/build.gradle.kts`.
- Android artifacts are debug-signed previews. A production release requires configuring a private release keystore through encrypted CI secrets, building `assembleRelease`/AAB, and publishing only that artifact. Never commit a keystore or password.
- Debug APK builds are not byte-for-byte reproducible because signing/build metadata can differ between runners; rely on the checksum generated in the same release job.
- Gateway wheels are pure Python, but runtime dependencies (`av`/FFmpeg, NumPy, Pillow, FastAPI, Uvicorn) are installed by pip from their own distributions and licenses.
- macOS checks live in the optional manual workflow while hosted macOS runner capacity is constrained; they do not block releases.

## Manual fallback

If Actions is unavailable, build/test from a clean checkout, generate SHA-256 checksums, then create a draft release and upload the exact tested wheel/APK. Do not upload files from an untrusted PR artifact without rebuilding them from the released tag.

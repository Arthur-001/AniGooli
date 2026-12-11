# AniGooli AI Agent Instructions

1. **Mandatory Version Bump & Auto-Release After Clean CI:**
   Whenever updating the application, making new changes, adding features, fixing bugs, or deleting code/assets, **always** increment `versionCode` (by `+1`) and update `versionName` (semantic versioning: patch `x.y.Z` for fixes/tweaks, minor `x.Y.0` for new features, major `X.0.0` for breaking changes) in `app/build.gradle.kts`.
   Whenever you push app changes to GitHub and the triggered `Build AniGooli APKs` workflow completes with `success` (no errors), **always** release the new version on GitHub by pushing the matching `v<versionName>` tag so `.github/workflows/release.yaml` publishes `AniGooli-v<versionName>.apk` (unless the user explicitly asks not to release or asks for a local-only commit).

2. **Cloud-Only Gradle Builds:**
   Local hardware is limited — **never** run `./gradlew` builds or tests locally. Push changes to GitHub (`Arthur-001/AniGooli`) and verify unit tests, lint, and Debug/Release APK builds via GitHub Actions (`.github/workflows/build-apk.yaml` and `.github/workflows/release.yaml`).

3. **Branding & Ownership:**
   AniGooli belongs to `Arthur-001` (`https://github.com/Arthur-001/AniGooli`, package `com.anigooli.app`). Do not introduce external Animite URLs, logos, or branding assets into the app UI or resources.

4. **Mandatory GitHub Actions Verification Until Success:**
   Whenever pushing commits or tags to GitHub, **always** continuously monitor the triggered GitHub Actions workflows (`gh run list` / `gh run watch -R Arthur-001/AniGooli`) until they finish. If any workflow fails, inspect the failed logs, fix the root cause, push again, and **always double-verify** until all triggered workflows (build, unit tests, and release) complete with `success`.

5. **Mistakes Learned Log (`mistakes-learned.md`):**
   Whenever you make a coding mistake (such as using out-of-date code/APIs, missing test/runtime guards, or introducing a bug caught in CI or logs), add a very short, compact entry explaining what you learned to `mistakes-learned.md` in the repository root. Review `mistakes-learned.md` before making changes and never repeat the same mistake.

6. **Backward Compatibility, Zero Data Loss & Post-Update Cleanup:**
   All code, database, preference, and storage changes **must** be strictly backward compatible and **never** cause user data loss (always write explicit non-destructive Room migrations and preserve existing offline lists, watch history, watched episodes, downloads, and preferences). After every app version update (`BuildConfig.VERSION_CODE` change), the app must automatically clean temporary debugging logs and temporary pre-buffer caches on startup without touching any permanent user data.

# Agent & Contributor Workflow

Instructions for agents and contributors making changes and cutting releases in **Better DS Get**.

## Pull Request & CI Checklist

1. **Sync with `origin/main` first** (`git fetch origin --tags && git pull --ff-only origin main`) and create a descriptive feature/fix branch.
2. **Write or update tests** under `app/src/test/java/com/antimirov/betterdsget/` for every behavioral change or bug fix.
3. **Verify locally** before pushing:
   ```bash
   ./gradlew test
   ./gradlew assembleRelease
   ```
4. **Update `CHANGELOG.md`** under a new `## [x.y.z] - YYYY-MM-DD` section (following Keep a Changelog format). The release workflow automatically extracts this exact section into the GitHub Release notes.
5. **Open a Pull Request** targeting `main` and wait for the **Build Signed Android APK** GitHub Actions workflow (`pull_request` check) to finish green before merging.

## Cutting a Release & Building a New Signed APK

1. Bump **`versionCode`** (+1) and **`versionName`** (`"x.y.z"`) in `app/build.gradle`.
2. Ensure `CHANGELOG.md` has a matching `## [x.y.z] - YYYY-MM-DD` heading.
3. After the PR is merged into `main`, create and push the matching annotated or lightweight tag on `main`:
   ```bash
   git checkout main && git pull --ff-only origin main
   git tag v<versionName>
   git push origin v<versionName>
   ```
4. Pushing `v*` triggers `.github/workflows/android.yml`, which runs tests, builds the unsigned release APK in an isolated job, signs it with the production keystore in a separate secret-scoped job, and publishes the GitHub Release with `better-ds-get-v<versionName>.apk` and the extracted `CHANGELOG.md` notes.
5. Wait for the tag workflow run to finish green and verify the GitHub Release asset is published.

# Release an Android APK

Use PowerShell 7.3 or later on the Windows signing computer. You need Git,
the GitHub CLI signed in with release access, a JDK, Android SDK 37.1 and
Build Tools 37.0.0. Cache the Gradle dependencies and Robolectric Android image first.
Use a Git checkout of current `main` so the APK includes its commit and you have the latest release script.

1. Increase `versionName` and `versionCode` in `app/build.gradle.kts`.
   The code must exceed the last published APK's code (10 for 0.5.1).
   Check third-party notices when dependencies change. Commit and review the result.
2. From the clean commit, run the commands below. Set `$out` to an empty
   folder outside the repo. Put the release notes in `$out/notes.md`.
   Include the new version, changes and required desktop versions in the notes.
   Use the new version in the APK name. Keep the existing signing key and
   Windows-protected password on the signing computer. Never generate a
   replacement key for an update. Losing access to the key or its password
   prevents updates to existing installs.

```powershell
$ErrorActionPreference = 'Stop'
$tools = "$env:ANDROID_HOME/build-tools/37.0.0"
$version = (Select-String -Path app/build.gradle.kts -Pattern 'versionName = "([^"]+)"').Matches.Groups[1].Value
$apk = "$out/Only-Whispers-$version.apk"
./scripts/test-release-android.ps1
./gradlew.bat --offline clean :app:testReleaseUnitTest :app:lintRelease :app:assembleRelease
if ($LASTEXITCODE) { throw 'Build or tests failed.' }
./scripts/sign-android.ps1 -Apk "$PWD/app/build/outputs/apk/release/app-release-unsigned.apk" -OutputApk $apk -BuildTools $tools
```

3. Check the signed APK and push the same commit to public `main`.
   Run the release script once. Add `-DraftOnly` to leave a verified draft.
   `main` can have newer commits by then. In that case run the script from current `main` and add
   `-Checkout <folder>` with a clean checkout of the commit in the APK.

```powershell
./scripts/release-android.ps1 -Apk $apk -BuildTools $tools -Notes "$out/notes.md"
```

The script checks the signer, source version, APK revision, public commit, tag and previous
APK code. It uploads the APK and SHA-256 file to a draft, downloads both
beside the local APK and checks their bytes before publishing.
If a command fails, inspect the remote release and tag before taking any action.
If a draft exists, verify its target commit and download both files to compare
their hashes with the local files. Publish that draft once all checks pass.
After publishing, check the tag commit and download the APK without signing in.

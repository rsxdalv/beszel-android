# Releasing

APKs are not committed. They are built, signed and published by GitHub Actions:

* `.github/workflows/ci.yml`, on every push and pull request: core tests, `animalsnifferMain`, app tests, lint and an unsigned
  `assembleRelease`. The real-hub suites are skipped there because `BESZEL_HUB_URL` is not set (run them locally, see `HARNESS.md`).
* `.github/workflows/release.yml`, on a tag `v*`: checks that the tag equals `versionName` in `app/build.gradle.kts`, runs the same
  checks, signs with the release key from the repository secrets, verifies the signature with `apksigner`, and creates a GitHub
  release with `beszel-agent-<version>.apk` and `SHA256SUMS`. Without the secrets the job fails; it never publishes an unsigned APK.

## Cutting a release
1. Bump `versionCode` (+1) and `versionName` in `app/build.gradle.kts`, merge to the default branch.
2. Tag the merge commit and push the tag:
   ```bash
   git tag v0.2.0 && git push origin v0.2.0
   ```
3. The release appears under **Releases** when the workflow finishes.

## One-time setup: the signing key
Create a key once and keep it (and its passwords) somewhere safe and offline. Android only installs an update over an app signed
with the same key, so losing it means every user has to uninstall and reinstall.

```bash
keytool -genkeypair -keystore beszel-release.jks -alias beszel -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=Beszel Android Agent"
```

Add four repository secrets (Settings -> Secrets and variables -> Actions, or secrets of the `release` environment):

| Secret | Value |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | `base64 -w0 beszel-release.jks` |
| `ANDROID_KEYSTORE_PASSWORD` | the store password |
| `ANDROID_KEY_ALIAS` | `beszel` (the alias above) |
| `ANDROID_KEY_PASSWORD` | the key password (same as the store password for a PKCS12 keystore) |

The job uses the `release` environment, so required reviewers can be added there to gate publishing.

Local signed builds keep working: put the `.jks` and a `keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`)
in `keystore/` (git-ignored) and run `./gradlew :app:assembleRelease`.

## Moving from the 0.1.0 APK
The 0.1.0 APK that used to be committed under `dist/` was signed with a throwaway key generated in a build sandbox. Releases
signed with your own key cannot install over it: uninstall 0.1.0 first. On Android 8+ `ANDROID_ID` is per signing key, so the
app's Beszel fingerprint changes too, and the hub will refuse the token ("fingerprint mismatch") until you remove the system
in the hub and add it again (or delete its fingerprint record).

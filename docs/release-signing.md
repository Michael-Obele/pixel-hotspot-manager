# Release signing

How signed release builds work in this repo, and the one-time setup the owner
does in GitHub. Plain version: you generate one keystore file once, put it in
GitHub as secrets, tag a version, and the workflow builds and publishes a
signed APK. Local builds without the env vars keep using the debug key.

## One-time setup

### 1. Generate the keystore (once, never commit it)

```sh
keytool -genkeypair -v \
  -keystore ~/phm-release.keystore \
  -alias phm \
  -keyalg RSA -keysize 2048 \
  -validity 10950 \
  -storepass 'YOUR_STORE_PASSWORD' \
  -keypass 'YOUR_KEY_PASSWORD'
```

Keep the generated file (`~/phm-release.keystore` in this example) **outside
this repo**, and remember both passwords.

> **Warning: losing this keystore loses the update identity.** Android only
> installs an update over an existing install if it is signed with the same
> key. If the keystore is lost, the app must be uninstalled and reinstalled
> fresh, losing its device names and history. Back the keystore and passwords
> up somewhere private (password manager / offline storage).

### 2. Encode it and create the secrets

```sh
base64 -w0 ~/phm-release.keystore > ~/phm-release.keystore.b64
```

Then create four secrets in the GitHub repo's `release` **environment**
(Repo Settings -> Environments -> New environment -> `release`), or with the
GitHub CLI:

```sh
gh secret set KEYSTORE_BASE64 --env release < ~/phm-release.keystore.b64
gh secret set KEY_ALIAS --env release --body "phm"
gh secret set KEY_STORE_PASSWORD --env release
gh secret set KEY_PASSWORD --env release
```

Secret names are exactly: `KEYSTORE_BASE64`, `KEY_ALIAS`,
`KEY_STORE_PASSWORD`, `KEY_PASSWORD`. The last two prompt for the value; the
first two are shown above.

## Cutting a release

1. Bump `version` in `package.json` (for example `1.0.1` -> `1.1.0`). The
   Gradle build derives `versionCode`/`versionName` from it. There are no
   other version fields to touch.
2. Commit, then tag and push:

   ```sh
   git tag v1.1.0
   git push origin v1.1.0
   ```

3. The workflow (`.github/workflows/release.yml`) builds the web app, syncs
   Capacitor, decodes the keystore, builds the signed release APK, verifies
   the signature is not the debug key, computes its sha256, and publishes
   `app-release.apk` plus `app-release.apk.sha256` on the GitHub release for
   the tag. Manual runs (`workflow_dispatch`) upload a workflow artifact
   instead of publishing.

If any secret is missing, the job fails before Gradle runs. It never falls
back to debug signing in CI.

## Local builds

Without the `PHM_*` environment variables, `./gradlew :app:assembleRelease`
falls back to the debug signing config (personal sideload builds). Setting
only some of the four variables is a hard Gradle error naming the missing
one. For local signed builds, copy `.env.release.example` to `.env.release`
(git-ignored; never commit real values) and export the variables:

```sh
set -a; source .env.release; set +a
cd android && ./gradlew :app:assembleRelease
```

# Releases

Every push to `main` publishes a new version by itself ([release.yml](../.github/workflows/release.yml)): it runs the tests, builds and signs the APKs, and
creates a GitHub release with notes and checksums. Installed apps find it within a day, or at once with *Settings › About › Check now*.

## Version numbers

`1.0.42` is `openacr.version` from `gradle.properties` (`1.0`) plus the number of commits (`42`). `versionCode` is 1000 plus that number, so it always
grows. Change `openacr.version` for a bigger step. Never rewrite the history of `main` after a release: the count could go down.

## Signing key

Four repository secrets (*Settings › Secrets and variables › Actions*):

| Secret | What goes in |
|---|---|
| `KEYSTORE_BASE64` | the keystore file as text: `base64 -w0 openacr.jks` (macOS: `base64 -i openacr.jks`) |
| `KEYSTORE_PASSWORD` | password of the keystore |
| `KEY_ALIAS` | name of the key in it |
| `KEY_PASSWORD` | password of the key, often the same as the keystore's |

No keystore yet?

```sh
keytool -genkeypair -v -keystore openacr.jks -alias openacr -keyalg RSA -keysize 4096 -validity 10000
```

Keep the file and its passwords somewhere safe. Android only installs an update that is signed with the same key, so a lost key means everybody has to
remove the app and install it again. Without the secrets the workflow still builds and tests, but publishes nothing. After adding them, start it by hand
once: *Actions › Build and release › Run workflow*.

Optional secrets for signing in to clouds are in [CLOUD_BACKUP.md](CLOUD_BACKUP.md).

## Notes for users

End a commit message with one or more lines like this, and they become the notes in the release and in the app:

```
Release-note: Calls in LINE are noticed again
```

Without such lines the commit titles are used. `[skip ci]` in a commit message publishes nothing.

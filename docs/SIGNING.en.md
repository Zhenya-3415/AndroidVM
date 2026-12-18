# APK signing

Every release is signed with **the same key**: Android installs an update over the existing app only if the signature matches. If you lose the key, installed copies can no longer be updated (only uninstall and reinstall).

Keys and passwords never go into the repository: `keys/`, `*.jks`, `*.keystore`, `*.p12`, `keystore.properties` etc. are in `.gitignore`, and CI fails if such a file ends up tracked by git.

## CI (GitHub Actions)

Repository secrets (Settings → Secrets and variables → Actions):

| Secret | Value |
|---|---|
| `AVM_KEYSTORE_BASE64` | keystore in base64 (`base64 -w0 keys/avm-release.jks`) |
| `AVM_KEYSTORE_PASSWORD` | keystore password |
| `AVM_KEY_ALIAS` | key alias (`androidvm`) |
| `AVM_KEY_PASSWORD` | key password (same as the keystore password for PKCS12) |

Optional: repository variable `AVM_CERT_SHA256` — the certificate fingerprint (hex, no colons). When set, CI refuses to publish an APK signed with any other key.

Without secrets (for example, a PR from a fork) CI builds a debug APK. It is signed with a random runner key and never reaches a release: the `release` job requires a signed APK.

## Locally and manually

1. Put the keystore at `keys/avm-release.jks`, copy `keystore.properties.example` to `keystore.properties` and fill it in.
2. `./gradlew assembleRelease` signs the APK automatically.
3. Sign an existing APK by hand (Android SDK build-tools):

```
apksigner sign --ks keys/avm-release.jks --ks-key-alias androidvm --out AndroidVM-signed.apk AndroidVM-unsigned.apk
apksigner verify --print-certs AndroidVM-signed.apk
```

## Backup

Keep the keystore and passwords in at least two places outside the repository (password manager, encrypted disk). A compromised key cannot be replaced without reinstalling the app for every user.

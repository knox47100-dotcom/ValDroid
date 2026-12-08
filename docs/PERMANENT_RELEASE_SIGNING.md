# Permanent Android release signing

ValDroid release builds must use one persistent Android signing identity. Never commit a keystore or private key to this repository.

## Required GitHub Actions repository secrets

Create these four repository secrets under Settings -> Secrets and variables -> Actions:

- `SIGNING_KEY_BASE64`: base64 encoding of the PKCS#12 keystore file.
- `SIGNING_STORE_PASSWORD`: keystore password.
- `SIGNING_KEY_ALIAS`: key alias inside the keystore.
- `SIGNING_KEY_PASSWORD`: private-key password.

Generate the PKCS#12 keystore ONCE and keep a secure offline backup. Do not regenerate it for later builds.

Example on a trusted computer with Java keytool:

```sh
keytool -genkeypair -v -keystore valdroid-release.p12 -storetype PKCS12 \
  -alias valdroid -keyalg RSA -keysize 4096 -validity 10000
base64 -w 0 valdroid-release.p12
```

Use the same chosen passwords and alias when adding the secrets. On macOS, use `base64 < valdroid-release.p12 | tr -d '\\n'` instead of `base64 -w 0`.

## Critical compatibility note

The fixed key created above establishes the signing identity for future installs and updates. It cannot retroactively match a previous APK signed with an ephemeral GitHub Actions debug keystore. Android will only update an installed app when the signing certificate matches or a valid signing-certificate lineage exists. Do not uninstall an existing installation or erase its data until the signer compatibility has been independently verified.

The build workflow intentionally fails instead of publishing an unsigned APK whenever any required secret is missing.

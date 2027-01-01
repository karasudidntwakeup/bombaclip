# Security

## Verify the Android release

Download the APK and `SHA256SUMS` from the same
[GitHub release](https://github.com/karasudidntwakeup/bombaclip/releases).
In that directory, run `sha256sum -c SHA256SUMS`. For v3.3.2, verify the
signature with the Android SDK Build Tools as well.

```sh
apksigner verify --print-certs bombaclip-3.3.2.apk
```

The Android package is `bombaclip.karasu`. The signing certificate SHA-256
fingerprint shared by v3.3.1 and v3.3.2 is

```text
5111998116ad67a33b08cbc4c79e5303879dc99511b8d13006e518a02cdbea7c
```

The file checksum changes with each build. Compare the certificate against
a previously trusted copy. If the signature fails or the signer changes
unexpectedly, stop the installation and keep your existing app.

## Protect your clipboard

- Use a private, trusted network and restrict the PC listener to trusted
  clients. The default listener binds to all interfaces on port 8080.
  Keep this port off the public internet.
- Configure a unique high-entropy random token on both devices. An empty
  server token disables discovery and allows unauthenticated manual reads
  and writes. Automatic mode uses HMAC-SHA256 proofs and short-lived HTTP
  credentials. The app searches with a fresh nonce and verifies the PC
  address and port before sending data. Manual mode sends the saved token
  as a bearer credential. The bundled server uses HTTP, so anyone observing
  traffic can read synced content and reuse exposed credentials until expiry
  or revocation. Keep UDP 38080 and the HTTP port on a trusted LAN.
  For encrypted transport, use an HTTPS endpoint you control. The Android
  client trusts both system and user-installed certificate authorities.
- Grant Shizuku access only if you want background text reads. Notification
  mirroring can expose login codes and messages on the PC. Turn it off
  separately from clipboard sync and revoke notification access in Android
  settings when you no longer need it.
- If a token leaks, stop sync and mirroring, replace the token on the server
  and phone, then restart the server. Keep tokens, personal clipboard data,
  signing keys and keystore passwords out of reports and commits.

## Report a security issue

Use the [repository security page](https://github.com/karasudidntwakeup/bombaclip/security)
if private reporting is available. Otherwise, request a private contact
channel from the maintainer in a new issue. Keep sensitive details out of
public issues. In private, include the affected version, Android version,
impact and a minimal reproduction using synthetic data.

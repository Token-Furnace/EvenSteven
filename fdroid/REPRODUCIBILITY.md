# Verifying EvenSteven APKs for F-Droid

The draft targets the full app. The launcher-only shell shares its package name and version. Use the full app and keep the draft disabled until the source build passes, the release is tagged and the developer certificate is pinned.

## Before signing

Use clean, independent builds of the same immutable Git revision. Build Linphone and the Go bridge from source using the recipe. Remove the vendored AMR plugin and set fdroidWithoutAmr=true before building. Keep keystore.properties outside both checkouts. Do not replace a failed native build with a cached library when grading source reproducibility.

The Go bridge records an absolute module replacement path even with trimpath. Run `bash scripts/build-tailscale-bridge.sh --reproducible` in each isolated builder. The recipe passes the same option. Each builder must have a private /tmp. The script creates /tmp/evensteven exclusively and refuses a pre-existing directory. Only the Go module is staged there. Compare the two native archives and both unsigned APKs. Preserve evidence of any difference before changing an input.

## Signing rehearsal

With Python 3.11+, fdroidserver 2.4.6, Android Build Tools 36.0.0, keytool and openssl on PATH, run from the repository root. Use a private temporary directory. The rehearsal creates and removes a disposable key and never needs the release keystore.

```sh
bash scripts/test_fdroid_rebuild.sh first-unsigned.apk second-unsigned.apk
```

Use apksigner with --alignment-preserved true for release signing. Its default realignment can change the local ZIP headers for uncompressed assets and break reconstruction even when the unsigned APKs match. Keep 16 KiB verification enabled.

## Independent release check

Obtain the expected lowercase SHA-256 certificate fingerprint from the trusted release record independently of the downloaded APK. Do not derive trust from the file being checked. Supply the unsigned APK rebuilt from the release tag.

```sh
python3 scripts/verify_fdroid_rebuild.py signed-release.apk rebuilt-unsigned.apk "$EXPECTED_CERT_SHA256"
```

The check verifies the reference certificate, rejects signed rebuilds and the wrong application payload, copies the signature using F-Droid's library, verifies the reconstructed APK, compares every byte and checks 64-bit ELF and ZIP alignment. It cannot attest to the origin of the two input files. Keep the build logs, source revision and independent dependency evidence with the result.

For submission use the official [reproducible builds guide](https://f-droid.org/en/docs/Reproducible_Builds/) and [metadata reference](https://f-droid.org/en/docs/Build_Metadata_Reference/). Binaries points to the stable signed APK URL. AllowedAPKSigningKeys pins the certificate fingerprint. Keep the complete native build instructions in the submission.

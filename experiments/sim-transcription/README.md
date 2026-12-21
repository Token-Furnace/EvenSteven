# SIM call transcription research archive

Parked from [#774](https://github.com/Token-Furnace/EvenSteven/pull/774) at `396a143d66c82b563c16db398bc490648c754a06`.
This directory is outside the Android source sets and Gradle project list. Keep it disconnected from builds, packaging and publication. No models, compiled libraries or recordings are included.

## Recover for research

Use a separate clean checkout of `8099d1d5f14febc673a215caaa42731733e86511`. From the checkout root, set `archive` to the absolute path of this archive in another checkout.

```sh
git apply --check "$archive/integration.patch"
cp -R "$archive/source/." .
cp -R "$archive/tests/." .
git apply "$archive/integration.patch"
git add app sip-api gradle/libs.versions.toml
git diff --cached --exit-code 396a143d66c82b563c16db398bc490648c754a06 --
```

The last check requires the original commit locally and should print no differences. Never apply this patch to a release branch. Retain the repository license and source attribution.

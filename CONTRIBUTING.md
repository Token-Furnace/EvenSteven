# Contributing to EvenSteven

Contributions are very welcome — whether it's bug reports, new VoIP provider presets, translations, or code improvements!

## Core Safety Rules
Before opening a pull request that touches call routing or telephony:
1. **Never introduce silent fallbacks** between SIP and SIM, or between different SIM cards / SIP accounts.
2. All routing changes must be covered by JVM unit tests in `CallRouterTest.kt` and pass `CallRouterStressTest.kt`.
3. **Zero GMS / Zero Telemetry:** Do not add Firebase, Play Services, analytics, or crash-reporting dependencies.

## Adding or Improving Translations
- Add/edit `app/src/main/res/values-<lang>/strings.xml` and register the locale in `app/src/main/res/xml/locales_config.xml`.
- Run `gradle testDebugUnitTest` — `LocalizationStressTest` automatically verifies XML validity, missing keys, and format placeholders (`%1$s`, `%1$d`).

## Local Verification
```bash
gradle testDebugUnitTest assembleDebug
```

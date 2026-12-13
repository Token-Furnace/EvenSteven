# EvenSteven development requirements

Google Play policy compliance is a release requirement for every change, including
experimental engines and merged dependencies. Read PLAY-READINESS.md. Verify the
current official policies before modifying sensitive features. Run the policy
tests and review the merged release manifest, bundle, disclosures and role-loss
behavior. Keep unverified builds out of production. Never include credentials,
private call records, debug fixtures or signing material. Preserve upstream
attribution and provide matching GPL source. Test one installed build of the
dialer family at a time on each device.

English is the default for development, examples and store copy. Respect the
Android language preference. Keep every advertised locale at full resource and
format parity. Store listings stay English-only until all supported locales
have equivalent listings. Do not stage partial translations elsewhere.

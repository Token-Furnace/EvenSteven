# EvenSteven development requirements

Google Play policy compliance is a release requirement for every change, including
experimental engines and merged dependencies. Read PLAY-READINESS.md. Verify the
current official policies before modifying sensitive features. Run the policy
tests and review the merged release manifest, bundle, disclosures and role-loss
behavior. Keep unverified builds out of production. Never include credentials,
private call records, debug fixtures or signing material. Preserve upstream
attribution and provide matching GPL source. Test one installed build of the
dialer family at a time on each device.

For every Play-facing change, record policy and data-flow impact in the PR,
including any SDK, permission, role, store copy or delivery changes. Follow the
release gates in PLAY-READINESS.md before any upload, including internal tests.
Never auto-accept terms, certify policy compliance or change signing enrollment.
Keep the developer-controlled app signing identity consistent across stores and
use a separate upload key. CI artifacts are for review only.

English is the default for development, examples and store copy. Respect the
Android language preference. Keep every advertised locale at full resource and
format parity. Store listings stay English-only until all supported locales
have equivalent listings. Do not stage partial translations elsewhere.

## Modularity is required

Keep contacts, cellular calls, role management, screening and carrier messaging
independent of optional SIP engines, VPNs, advanced recording and codecs.
Use feature-api for platform-independent contracts. Keep SDK imports and native
initialization behind adapters. Do not add optional native payloads to the base
or expand its legacy inventory to pass CI. Shrink that inventory as modules move.
For Google Play, use Play Feature Delivery for on-demand executable code.
Preserve a Play-independent build. Test absent, disabled, failed installation,
restart, role loss and teardown. Never route a failed feature through another
engine, transport or SIM without explicit consent. Verify the actual bundle
and per-device splits before claiming download savings or optional delivery.

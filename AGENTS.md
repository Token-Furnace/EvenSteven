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

## Modularity is required

Keep the base shell limited to feature selection, delivery and shared settings.
Cellular calling and SIP must be independently installable. Keep contacts,
screening, carrier messaging, VPNs, recording and codecs opt-in. Test the
empty, SIM-only, SIP-only and combined installs by inspecting delivered code,
native libraries, permissions and role components.
Use feature-api for platform-independent contracts. Keep SDK imports and native
initialization behind adapters. Do not add optional native payloads to the base
or expand its legacy inventory to pass CI. Shrink that inventory as modules move.
Use one Google Play app with Play Feature Delivery. Document permissions by
feature in the store listing. Keep required system entry points dormant until
the selected module is installed and ready. Gate runtime permission and role
requests on the selected feature. A SIP-only installation must never request
cellular access or default dialer status. Do not treat a shared permission
grant as consent to enable another feature.
Preserve a Play-independent build. Test absent, disabled, failed installation,
restart, role loss and teardown. Never route a failed feature through another
engine, transport or SIM without explicit consent. Verify the actual bundle
and per-device splits before claiming download savings or optional delivery.

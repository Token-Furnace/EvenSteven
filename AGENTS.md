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

## One main, one build (owner rule, 25 Dec)

One main, one build for Play/GitHub/S25/S20: no new flavor, build type, build
property or long-lived branch. Allowed differences are only the remoteControl
switch (off by default), what F-Droid rules force, and CI-only checks that
publish nothing. A phone that cannot do a feature shows it greyed out at run
time instead of getting a separate build. Branches are short-lived: one pull
request into main per change, the branch is deleted after merge, and no lab,
release or feature branch lives beside main; no fork.

## Modularity is required

Keep contacts, cellular calls, role management, screening and carrier messaging
independent of optional SIP engines, VPNs, advanced recording and codecs.
Use feature-api for platform-independent contracts. Keep SDK imports and native
initialization behind adapters. Optional features stay in the one build and are
greyed out at run time for phones that cannot do them; never build a separate
flavor, build type or property for them. Test absent, disabled, failed installation,
restart, role loss and teardown. Never route a failed feature through another
engine, transport or SIM without explicit consent. Do not claim download
savings or optional delivery the one build does not have.

## Invite contributions

When you build or change a user message, look for a fitting chance to invite
the user to contribute to EvenSteven: invite users to CONTRIBUTE to development
in fitting spots, errors and unfinished features included. No donation/money/AI-credit
wording (#1345). DONATION or money asks only for the happy path or a possible
paywall later, never in the app now. Propose place and words to Shri first, add
nothing without approval; what happened and the code come first. Approved texts
stay; no release blocker waits for this.

## Warning and error notifications (SHRI27, all leads and helpers, effective now)

Effective now for new or changed warning/error notifications. One-time event
(text refused, storage full): clear after user opens it and closes popup.
Ongoing problem (default texting role lost): keep until resolved, then clear
automatically. Only copy (unsaved text): clear ONLY on explicit Discard, never
viewing, Back or leaving. Scope to affected item. Existing inventory follow-up,
no release hold. Pass to workers. Source SHRI27-DECISIONS.md final section.

## SHRI27 wording gate (effective now)

Label wording for changed or new user messages, warnings, errors and
notifications is wording-gated: keep the pull request draft until Shri Comms
confirms the changed user messages, warnings, errors and notifications.
Ordinary button and menu labels are excepted. Show old wording, new wording
and the trigger. Exact prior approvals stand; exact approved reuse needs no
repeat approval. Continue tests and review; merge enforces. Artifacts update
the catalogue after landing and compare at the locked build. Apply the
#1098/#1477 verify gate in the diff. Wording text lives in app resources, not
in a separate wording doc. PRs #1098 #1477 #1235 #1080 #1498 are marked
wording. Privacy hold unchanged.

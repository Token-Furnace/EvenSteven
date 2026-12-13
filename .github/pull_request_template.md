Closes #<issue number>

## Change

- What will users notice, including changes to defaults?
- What is out of scope? Link prerequisite issues and PRs.
- How can reviewers reproduce the original behavior and verify the fix?

## Verification

Use synthetic data. Remove personal information, credentials, call records and signing material. Mark inapplicable checks with a reason.

- Tested commit, variant and artifact SHA-256
- Exact build and test commands
- Passed, failed and skipped counts with links to sanitized evidence
- Device or emulator, Android version, ABI, route and observed result
- Untested paths and known limitations

## Review

- [ ] Verified one installed dialer build at a time on each test device.
- [ ] Checked module boundaries, base payload and optional feature absence, failure and teardown.
- [ ] Checked that route failures cannot silently switch engines, transports or SIMs.
- [ ] Reviewed merged permissions, role loss, privacy disclosures and Google Play requirements in PLAY-READINESS.md.
- [ ] Described rollback and the impact on existing settings and data.

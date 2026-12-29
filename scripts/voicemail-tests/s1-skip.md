# S1 RFC 3842 parser tests - SKIP naming #1463

Matrix S1: "Parse yes/no, counts, urgent counts, missing fields, huge and malformed bodies | Unit".
The MWI module is NOT BUILT on main (#1463, later): engine-baresip k_modules
(jni_baresip_shim.c:1055-1058) has no mwi, repo-wide grep Message-Summary/Messages-Waiting zero matches.
RFC 3842 parser tests are exactly #1463 acceptance item 1 ("Parser tests: yes/no, counts, urgent counts,
missing fields, oversized and malformed bodies") - owned by that job; this matrix test does NOT duplicate them.

Until #1463 lands, S1 stays skipped here naming #1463. When it lands, the matrix row is satisfied by that
job's acceptance run plus this package's PBX-side MWI body fixture checks (s2s3-mwi.sh). Nothing fakes a pass.

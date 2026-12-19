package org.evensteven.phone.devfixture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.sip.sipUri
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.TurnRelayTransport
import java.io.File

/**
 * JVM unit tests for the debug-only developer SIP account fixture. Every fixture below is
 * synthetic (`lab.example.net` documentation hosts, `lab-use-only-*` passwords); no real
 * credential is involved.
 *
 * Covered: the valid import path, malformed input, duplicate handling, one-use consumption,
 * preservation of existing accounts, and error redaction. The last group runs the whole
 * [DebugSipFixtureImporter] against a temporary file and an in-memory store, so the one-use
 * and "never overwrite an existing line" guarantees are proven end to end, not just planned.
 */
class DebugSipFixtureImporterTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class FakeStore(
        initial: List<SipAccount> = emptyList(),
        private val undecryptable: Boolean = false,
        private val refuseSaves: Boolean = false
    ) : FixtureAccountStore {
        val lines = initial.toMutableList()
        override fun getAccounts(): List<SipAccount> = lines.toList()
        override fun saveAccount(account: SipAccount): Boolean {
            if (refuseSaves) return false
            lines.add(account)
            return true
        }

        override fun hasUndecryptableStore(): Boolean = undecryptable
    }

    private fun obj(vararg members: Pair<String, String>): String =
        members.joinToString(",\n") { "\"${it.first}\": ${it.second}" }.let { "{\n$it\n}" }

    private fun doc(vararg accounts: String): String {
        val body = accounts.joinToString(",\n") { it.trimIndent() }
        return "{\n  \"version\": 1,\n  \"accounts\": [\n$body\n  ]\n}"
    }

    private fun minimalAccount(
        username: String = "\"1001\"",
        domain: String = "\"pbx.lab.example.net\""
    ): String = obj(
        "username" to username,
        "password" to "\"lab-use-only-l1\"",
        "domain" to domain
    )

    private fun fixtureFile(text: String): File =
        temp.newFile("dev_sip_fixture.json").apply { writeText(text) }

    private fun expectRejection(fixtureText: String, expectedInReason: String? = null): String =
        try {
            SipFixtureParser.parse(fixtureText)
            fail("Expected SipFixtureFormatException")
            throw AssertionError("unreachable")
        } catch (e: SipFixtureFormatException) {
            val reason = e.message.orEmpty()
            if (expectedInReason != null) {
                assertTrue("reason was: $reason", reason.contains(expectedInReason))
            }
            reason
        }

    private fun existingLine(username: String, domain: String): SipAccount = SipAccount(
        displayName = "Existing line",
        username = username,
        password = "stored-secret",
        domain = domain
    )

    // =====================================================================
    // Valid import
    // =====================================================================

    @Test
    fun parse_fullEntry_mapsEveryFieldOntoTheModel() {
        val text = doc(
            obj(
                "displayName" to "\"Lab TLS Line\"",
                "username" to "\"1001\"",
                "authUsername" to "\"1001\"",
                "password" to "\"lab-use-only-l1\"",
                "domain" to "\"pbx.lab.example.net\"",
                "port" to "5061",
                "outboundProxy" to "\"proxy.lab.example.net:5070\"",
                "transport" to "\"TLS\"",
                "enabled" to "true",
                "mediaEncryption" to "\"SRTP\"",
                "mediaEncryptionMandatory" to "true",
                "callerIdName" to "\"Bugs Bunny\""
            )
        )
        val account = SipFixtureParser.parse(text).single().toSipAccount()
        assertEquals("Bugs Bunny", account.callerIdName)

        assertEquals("Lab TLS Line", account.displayName)
        assertEquals("1001", account.username)
        assertEquals("1001", account.authUsername)
        assertEquals("lab-use-only-l1", account.password)
        assertEquals("pbx.lab.example.net", account.domain)
        assertEquals(5061, account.port)
        assertEquals("proxy.lab.example.net:5070", account.outboundProxy)
        assertEquals(SipTransport.TLS, account.transport)
        assertTrue(account.enabled)
        assertEquals(SipMediaEncryption.SRTP, account.mediaEncryption)
        assertTrue(account.mediaEncryptionMandatory)
        assertEquals("sip:1001@pbx.lab.example.net", account.sipUri)
    }
    @Test
    fun parse_dirtyCallerIdName_isSanitized() {
        val text = doc(
            obj(
                "username" to "\"1001\"",
                "password" to "\"p\"",
                "domain" to "\"pbx.lab.example.net\"",
                "callerIdName" to "\"  Bad \\\"Name\\\"  \""
            )
        )
        val account = SipFixtureParser.parse(text).single().toSipAccount()
        assertEquals("Bad Name", account.callerIdName)
    }
    @Test
    fun parse_overlongCallerIdName_isCutTo15() {
        // Issue #557: 'Cape Breton Comforts' (20) goes out as first 15.
        val text = doc(
            obj(
                "username" to "\"1001\"",
                "password" to "\"p\"",
                "domain" to "\"pbx.lab.example.net\"",
                "callerIdName" to "\"Cape Breton Comforts\""
            )
        )
        val account = SipFixtureParser.parse(text).single().toSipAccount()
        assertEquals("Cape Breton Com", account.callerIdName)
        assertEquals(15, account.callerIdName.length)
    }



    @Test
    fun parse_signalingProxyEntry_mapsEveryFieldOntoTheModel() {
        val text = doc(
            obj(
                "username" to "\"1001\"",
                "password" to "\"p\"",
                "domain" to "\"pbx.lab.example.net\"",
                "transport" to "\"TLS\"",
                "signalingProxyType" to "\"SOCKS5\"",
                "signalingProxyHost" to "\"socks.lab.example.net:1081\"",
                "signalingProxyPort" to "null",
                "signalingProxyUsername" to "\" socks-user \"",
                "signalingProxyPassword" to "\" lab-socks-pass \"",
                "signalingProxyAuthRequired" to "true"
            )
        )
        val account = SipFixtureParser.parse(text).single().toSipAccount()

        assertEquals(SignalingProxyType.SOCKS5, account.signalingProxyType)
        assertEquals("socks.lab.example.net:1081", account.signalingProxyHost)
        assertNull(account.signalingProxyPort)
        assertEquals("socks-user", account.signalingProxyUsername)
        assertEquals(" lab-socks-pass ", account.signalingProxyPassword)
        assertTrue(account.signalingProxyAuthRequired)
        // The SIP outbound proxy / route identity are untouched by the SOCKS fields.
        assertEquals("", account.outboundProxy)
        assertEquals("pbx.lab.example.net", account.domain)
    }

    @Test
    fun parse_explicitSignalingProxyPortIsCarried() {
        val text = doc(
            obj(
                "username" to "\"1001\"",
                "password" to "\"p\"",
                "domain" to "\"pbx.lab.example.net\"",
                "signalingProxyType" to "\"SOCKS5\"",
                "signalingProxyHost" to "\"socks.lab.example.net\"",
                "signalingProxyPort" to "1082"
            )
        )
        val account = SipFixtureParser.parse(text).single().toSipAccount()
        assertEquals(1082, account.signalingProxyPort)
    }

    @Test
    fun parse_invalidSignalingProxyFieldsAreRejectedWithoutEchoingValues() {
        val secret = "lab-socks-secret-9f3a"
        fun entry(vararg extra: Pair<String, String>) = doc(
            obj(
                "username" to "\"1001\"", "password" to "\"p\"",
                "domain" to "\"pbx.lab.example.net\"", *extra
            )
        )
        for ((key, value, field) in listOf(
            Triple("signalingProxyType", "\"socks5\"", "signalingProxyType"),
            Triple("signalingProxyType", "\"SOCKS4\"", "signalingProxyType"),
            Triple("signalingProxyPort", "0", "signalingProxyPort"),
            Triple("signalingProxyPort", "70000", "signalingProxyPort"),
            Triple("signalingProxyPort", "\"1080\"", "signalingProxyPort"),
            Triple("signalingProxyHost", "\"socks.lab.example.net:0\"", "signalingProxyHost"),
            Triple("signalingProxyHost", "\"sip://socks.lab.example.net\"", "signalingProxyHost"),
            Triple("signalingProxyHost", "\"not a host!\"", "signalingProxyHost"),
            Triple("signalingProxyUsername", "\"bad user\"", "signalingProxyUsername"),
            Triple("signalingProxyAuthRequired", "\"true\"", "signalingProxyAuthRequired")
        )) {
            val reason = expectRejection(entry(key to value), field)
            assertFalse("reason must not echo the fixture value: $reason", reason.contains(secret))
        }
        val byPassword = entry("signalingProxyPassword" to "\"$secret\\u0007\"")
        val reason = expectRejection(byPassword, "signalingProxyPassword")
        assertFalse(reason.contains(secret))
    }

    @Test
    fun parse_socksTurnEntry_mapsAllProxyTlsAndTurnFieldsOntoModel() {
        val longTurnToken = "cf-turn-token-" + "a".repeat(120)
        val text = doc(
            obj(
                "username" to "\"1001\"",
                "password" to "\"sip-secret\"",
                "domain" to "\"pbx.lab.example.net\"",
                "port" to "5061",
                "transport" to "\"TLS\"",
                "mediaEncryption" to "\"SRTP\"",
                "mediaEncryptionMandatory" to "true",
                "signalingProxyType" to "\"SOCKS5\"",
                "signalingProxyHost" to "\"socks-tls.lab.example.net\"",
                "signalingProxyPort" to "443",
                "signalingProxyUsername" to "\"socks-user\"",
                "signalingProxyPassword" to "\" socks-secret \"",
                "signalingProxyAuthRequired" to "true",
                "signalingProxyTls" to "true",
                "mediaRelayPolicy" to "\"RELAY_ONLY\"",
                "turnRelayHost" to "\"turn.lab.example.net\"",
                "turnRelayPort" to "443",
                "turnRelayUsername" to "\" $longTurnToken \"",
                "turnRelayPassword" to "\" turn-secret-verbatim \"",
                "turnRelayRealm" to "\" turn.lab.example.net \"",
                "turnRelayTransport" to "\"TLS\""
            )
        )
        val account = SipFixtureParser.parse(text).single().toSipAccount()

        assertEquals(SignalingProxyType.SOCKS5, account.signalingProxyType)
        assertEquals("socks-tls.lab.example.net", account.signalingProxyHost)
        assertEquals(443, account.signalingProxyPort)
        assertEquals("socks-user", account.signalingProxyUsername)
        assertEquals(" socks-secret ", account.signalingProxyPassword)
        assertTrue(account.signalingProxyAuthRequired)
        assertTrue(account.signalingProxyTls)
        assertEquals(MediaRelayPolicy.RELAY_ONLY, account.mediaRelayPolicy)
        assertEquals("turn.lab.example.net", account.turnRelayHost)
        assertEquals(443, account.turnRelayPort)
        assertEquals(longTurnToken, account.turnRelayUsername)
        assertEquals(" turn-secret-verbatim ", account.turnRelayPassword)
        assertEquals("turn.lab.example.net", account.turnRelayRealm)
        assertEquals(TurnRelayTransport.TLS, account.turnRelayTransport)
    }

    @Test
    fun parse_invalidSocksTlsOrTurnFieldsRejectedWithoutEchoingValues() {
        val secret = "lab-turn-secret-8e1c"
        fun entry(vararg extra: Pair<String, String>) = doc(
            obj(
                "username" to "\"1001\"", "password" to "\"p\"",
                "domain" to "\"pbx.lab.example.net\"", *extra
            )
        )
        for ((key, value, field) in listOf(
            Triple("signalingProxyTls", "\"true\"", "signalingProxyTls"),
            Triple("mediaRelayPolicy", "\"FORCE\"", "mediaRelayPolicy"),
            Triple("turnRelayHost", "\"not a turn host!\"", "turnRelayHost"),
            Triple("turnRelayHost", "\"turn.lab.example.net:0\"", "turnRelayHost"),
            Triple("turnRelayPort", "0", "turnRelayPort"),
            Triple("turnRelayPort", "70000", "turnRelayPort"),
            Triple("turnRelayPort", "\"443\"", "turnRelayPort"),
            Triple("turnRelayUsername", "\"bad user\"", "turnRelayUsername"),
            Triple("turnRelayRealm", "\"bad realm\"", "turnRelayRealm"),
            Triple("turnRelayTransport", "\"QUIC\"", "turnRelayTransport"),
            Triple("turnRelayTransport", "\"tls\"", "turnRelayTransport")
        )) {
            val reason = expectRejection(entry(key to value), field)
            assertFalse("reason must not echo secret: $reason", reason.contains(secret))
        }
        val byTurnPassword = entry("turnRelayPassword" to "\"$secret\\u0007\"")
        val reason = expectRejection(byTurnPassword, "turnRelayPassword")
        assertFalse(reason.contains(secret))
    }

    @Test
    fun parse_minimalEntry_appliesModelDefaults() {
        val account = SipFixtureParser.parse(doc(minimalAccount())).single().toSipAccount()

        assertEquals("", account.displayName)
        assertEquals("", account.authUsername)
        assertEquals("", account.outboundProxy)
        assertEquals(SignalingProxyType.NONE, account.signalingProxyType)
        assertEquals("", account.signalingProxyHost)
        assertNull(account.signalingProxyPort)
        assertEquals("", account.signalingProxyUsername)
        assertEquals("", account.signalingProxyPassword)
        assertFalse(account.signalingProxyAuthRequired)
        assertFalse(account.signalingProxyTls)
        assertEquals(MediaRelayPolicy.OFF, account.mediaRelayPolicy)
        assertEquals("", account.turnRelayHost)
        assertNull(account.turnRelayPort)
        assertEquals("", account.turnRelayUsername)
        assertEquals("", account.turnRelayPassword)
        assertEquals("", account.turnRelayRealm)
        assertEquals(TurnRelayTransport.TLS, account.turnRelayTransport)
        assertEquals(SipTransport.UDP, account.transport)
        assertEquals(5060, account.port)
        assertTrue(account.enabled)
        assertEquals(SipMediaEncryption.NONE, account.mediaEncryption)
        assertFalse(account.mediaEncryptionMandatory)
    }

    @Test
    fun parse_transportDefaultDrivesPortWhenOmitted() {
        for (transport in SipTransport.entries) {
            val text = doc(
                obj(
                    "username" to "\"1001\"",
                    "password" to "\"p\"",
                    "domain" to "\"pbx.lab.example.net\"",
                    "transport" to "\"${transport.name}\""
                )
            )
            val account = SipFixtureParser.parse(text).single().toSipAccount()
            assertEquals(transport, account.transport)
            assertEquals(transport.defaultPort, account.port)
        }
    }

    @Test
    fun parse_passwordIsPreservedExactly() {
        val text = doc(
            obj(
                "username" to "\"1001\"",
                "password" to "\" lab-use-only padded \"",
                "domain" to "\"pbx.lab.example.net\""
            )
        )
        assertEquals(" lab-use-only padded ", SipFixtureParser.parse(text).single().toSipAccount().password)
    }

    @Test
    fun parse_jsonEscapesAreDecoded() {
        val text = doc(
            obj(
                "displayName" to "\"Lab \\u00e4ccount\"",
                "username" to "\"1001\"",
                "password" to "\"p\\u00e4ss\"",
                "domain" to "\"pbx.lab.example.net\""
            )
        )
        val account = SipFixtureParser.parse(text).single().toSipAccount()
        assertEquals("Lab äccount", account.displayName)
        assertEquals("päss", account.password)
    }

    @Test
    fun parse_acceptsHostnameIpv4ShortNameAndBracketedIpv6() {
        val hosts = listOf("192.168.10.20", "pbx", "fritz.box", "pbx.lab.example.net", "[2001:db8::10]")
        val text = doc(
            *hosts.mapIndexed { i, host ->
                obj("username" to "\"100${i + 1}\"", "password" to "\"p\"", "domain" to "\"$host\"")
            }.toTypedArray()
        )
        assertEquals(hosts, SipFixtureParser.parse(text).map { it.domain })
    }

    // =====================================================================
    // Malformed input
    // =====================================================================

    @Test
    fun parse_truncatedJsonIsRejected() {
        expectRejection("{\"version\": 1, \"accounts\": [{\"username\": \"1001\"")
    }

    @Test
    fun parse_trailingContentIsRejected() {
        expectRejection(doc(minimalAccount()) + " trailing")
    }

    @Test
    fun parse_duplicateJsonKeyIsRejected() {
        expectRejection(
            "{\n  \"version\": 1,\n  \"version\": 1,\n  \"accounts\": [" + minimalAccount() + "\n  ]\n}",
            "duplicate object key"
        )
    }

    @Test
    fun parse_excessiveNestingIsRejected() {
        val deep = "[".repeat(40) + "1" + "]".repeat(40)
        expectRejection(
            doc(obj("username" to "\"1001\"", "password" to "\"p\"", "junk" to deep)),
            "nesting deeper"
        )
    }

    @Test
    fun parse_wrongOrMissingVersionIsRejected() {
        val body = minimalAccount().trimIndent()
        expectRejection("{\n  \"version\": 2,\n  \"accounts\": [\n$body\n  ]\n}", "unsupported fixture version")
        expectRejection("{\n  \"accounts\": [\n$body\n  ]\n}", "missing the required 'version' key")
        expectRejection("{\n  \"version\": \"1\",\n  \"accounts\": [\n$body\n  ]\n}", "must be an integer")
        expectRejection("{\n  \"version\": 1.0,\n  \"accounts\": [\n$body\n  ]\n}", "must be an integer")
    }

    @Test
    fun parse_missingOrEmptyAccountsIsRejected() {
        expectRejection("{\n  \"version\": 1\n}", "missing the required 'accounts' key")
        expectRejection("{\n  \"version\": 1, \"accounts\": {} }", "must be an array")
        expectRejection("{\n  \"version\": 1, \"accounts\": [] }", "must not be empty")
    }

    @Test
    fun parse_accountCountLimitIsEnforced() {
        val many = (1..33).joinToString(",\n") {
            obj("username" to "\"10$it\"", "password" to "\"p\"", "domain" to "\"pbx.lab.example.net\"")
        }
        expectRejection("{\n  \"version\": 1,\n  \"accounts\": [\n$many\n  ]\n}", "at most 32")
    }

    @Test
    fun parse_unknownTopLevelAndUnknownEntryKeysAreRejected() {
        expectRejection(
            "{\n  \"version\": 1,\n  \"source\": \"lab\",\n  \"accounts\": [" + minimalAccount() + "]\n}",
            "unsupported top-level key"
        )
        expectRejection(
            doc(obj("username" to "\"1001\"", "password" to "\"p\"", "domain" to "\"pbx.lab.example.net\"", "preset" to "\"VOIP_MS\"")),
            "unsupported key"
        )
    }

    @Test
    fun parse_invalidPortsAreRejected() {
        for (port in listOf("0", "70000", "\"5061\"", "5061.5", "true", "null")) {
            expectRejection(
                doc(obj("username" to "\"1001\"", "password" to "\"p\"", "domain" to "\"pbx.lab.example.net\"", "port" to port)),
                "port"
            )
        }
        expectRejection(
            doc(obj("username" to "\"1001\"", "password" to "\"p\"", "domain" to "\"pbx.lab.example.net\"", "port" to "0")),
            "must be between 1 and 65535"
        )
    }

    @Test
    fun parse_invalidDomainsAreRejected() {
        for (host in listOf(
            "\"\"",
            "\"pbx.lab.example.net:5061\"",
            "\"sip:pbx.lab.example.net\"",
            "\"pbx .lab\"",
            "\"-pbx.lab\"",
            "\"pbx..lab\"",
            "\"under_score.lab\""
        )) {
            expectRejection(
                doc(obj("username" to "\"1001\"", "password" to "\"p\"", "domain" to host)),
                "domain"
            )
        }
    }

    @Test
    fun parse_invalidUsernamesAndPasswordsAreRejected() {
        for (username in listOf("\"\"", "\"1001@pbx.lab.example.net\"", "\"10 01\"", "\"100\\u0007\"")) {
            expectRejection(
                doc(obj("username" to username, "password" to "\"p\"", "domain" to "\"pbx.lab.example.net\"")),
                "username"
            )
        }
        expectRejection(
            doc(obj("password" to "\"p\"", "domain" to "\"pbx.lab.example.net\"")),
            "missing the required 'username' key"
        )
        for (password in listOf("\"\"", "\"p\\u0007w\"")) {
            expectRejection(
                doc(obj("username" to "\"1001\"", "password" to password, "domain" to "\"pbx.lab.example.net\"")),
                "password"
            )
        }
        expectRejection(
            doc(obj("username" to "\"1001\"", "domain" to "\"pbx.lab.example.net\"")),
            "missing the required 'password' key"
        )
    }

    @Test
    fun parse_enumsAreStrict() {
        expectRejection(
            doc(obj("username" to "\"1001\"", "password" to "\"p\"", "domain" to "\"pbx.lab.example.net\"", "transport" to "\"tls\"")),
            "must be one of UDP, TCP, TLS"
        )
        expectRejection(
            doc(obj("username" to "\"1001\"", "password" to "\"p\"", "domain" to "\"pbx.lab.example.net\"", "mediaEncryption" to "\"srtp\"")),
            "must be one of NONE, SRTP, DTLS, ZRTP"
        )
    }

    @Test
    fun parse_invalidOutboundProxiesAreRejectedAndValidOnesAccepted() {
        for (proxy in listOf(
            "\"proxy.lab.example.net:0\"",
            "\"proxy.lab.example.net:70000\"",
            "\"proxy:1:2\"",
            "\"sip://proxy.lab.example.net\"",
            "\"[2001:db8::1\""
        )) {
            expectRejection(
                doc(obj("username" to "\"1001\"", "password" to "\"p\"", "domain" to "\"pbx.lab.example.net\"", "outboundProxy" to proxy)),
                "outboundProxy"
            )
        }
        for (proxy in listOf("\"proxy.lab.example.net:5070\"", "\"[2001:db8::1]:5060\"", "\"proxy.lab.example.net\"")) {
            val account = SipFixtureParser.parse(
                doc(obj("username" to "\"1001\"", "password" to "\"p\"", "domain" to "\"pbx.lab.example.net\"", "outboundProxy" to proxy))
            ).single().toSipAccount()
            assertEquals(proxy.removeSurrounding("\""), account.outboundProxy)
        }
    }

    @Test
    fun parse_validatesIpv6DomainAndProxyStructure() {
        for (host in listOf("[:]", "[2001:db8::1::2]", "[12345::1]", "[1:2:3:4:5:6:7]")) {
            expectRejection(doc(minimalAccount(domain = "\"$host\"")), "domain")
            expectRejection(
                doc(obj("username" to "\"1001\"", "password" to "\"p\"", "domain" to "\"pbx.lab.example.net\"",
                    "outboundProxy" to "\"$host:5060\"")),
                "outboundProxy"
            )
        }
        for (host in listOf("[::]", "[2001:DB8::1]", "[1:2:3:4:5:6:7:8]", "[::ffff:192.0.2.1]")) {
            val account = SipFixtureParser.parse(
                doc(obj("username" to "\"1001\"", "password" to "\"p\"", "domain" to "\"$host\"",
                    "outboundProxy" to "\"$host:5060\""))
            ).single()
            assertEquals(host, account.domain)
            assertEquals("$host:5060", account.outboundProxy)
        }
    }

    // =====================================================================
    // Duplicates
    // =====================================================================

    @Test
    fun parse_duplicateIdentitiesWithinOneFixtureRejectTheWholeDocument() {
        val reason = expectRejection(
            doc(
                obj("username" to "\"1001\"", "password" to "\"p\"", "domain" to "\"pbx.lab.example.net\""),
                obj("username" to "\"1001\"", "password" to "\"other\"", "domain" to "\"PBX.Lab.Example.NET\"")
            ),
            "duplicates accounts[0]"
        )
        assertTrue(reason.contains("accounts[1]"))
        assertFalse(reason.contains("1001"))
        assertFalse(reason.contains("other"))
    }

    // =====================================================================
    // Idempotency / preservation planning
    // =====================================================================

    @Test
    fun plan_emptyStoreImportsEveryEntryInOrder() {
        val text = doc(
            obj("username" to "\"1001\"", "password" to "\"p\"", "domain" to "\"pbx.lab.example.net\""),
            obj("username" to "\"1002\"", "password" to "\"p\"", "domain" to "\"pbx2.lab.example.net\"")
        )
        val plan = SipFixtureImporter.plan(SipFixtureParser.parse(text), emptyList())
        assertEquals(listOf("1001", "1002"), plan.accountsToImport.map { it.username })
        assertEquals(0, plan.skippedExistingCount)
    }

    @Test
    fun plan_alreadyProvisionedIdentityIsSkipped() {
        val plan = SipFixtureImporter.plan(
            SipFixtureParser.parse(doc(minimalAccount())),
            listOf(existingLine("1001", "pbx.lab.example.net"))
        )
        assertTrue(plan.accountsToImport.isEmpty())
        assertEquals(1, plan.skippedExistingCount)
    }

    @Test
    fun plan_identityIgnoresDomainCaseAndLegacyRealmSuffix() {
        val plan = SipFixtureImporter.plan(
            SipFixtureParser.parse(doc(minimalAccount(domain = "\"PBX.LAB.EXAMPLE.NET\""))),
            listOf(existingLine("1001@legacy.example.net", "pbx.lab.example.net"))
        )
        assertTrue(plan.accountsToImport.isEmpty())
        assertEquals(1, plan.skippedExistingCount)
    }

    @Test
    fun parseAndPlan_preserveCaseDistinctSipUsers() {
        val entries = SipFixtureParser.parse(doc(
            obj("username" to "\"Alice\"", "password" to "\"p\"", "domain" to "\"PBX.lab.example.net\""),
            obj("username" to "\"alice\"", "password" to "\"p\"", "domain" to "\"pbx.lab.example.net\"")
        ))
        assertEquals(listOf("Alice", "alice"), entries.map { it.username })
        val plan = SipFixtureImporter.plan(entries, listOf(existingLine("Alice@legacy.example.net", "pbx.lab.example.net")))
        assertEquals(listOf("alice"), plan.accountsToImport.map { it.username })
        assertEquals(1, plan.skippedExistingCount)
    }

    @Test
    fun plan_mixedStoreImportsOnlyNewIdentities() {
        val text = doc(
            obj("username" to "\"1001\"", "password" to "\"p\"", "domain" to "\"pbx.lab.example.net\""),
            obj("username" to "\"2002\"", "password" to "\"p\"", "domain" to "\"pbx2.lab.example.net\"")
        )
        val plan = SipFixtureImporter.plan(
            SipFixtureParser.parse(text),
            listOf(existingLine("1001", "pbx.lab.example.net"))
        )
        assertEquals(listOf("2002"), plan.accountsToImport.map { it.username })
        assertEquals(1, plan.skippedExistingCount)
    }

    // =====================================================================
    // End-to-end run: one-use, preservation, redaction
    // =====================================================================

    @Test
    fun run_validFixtureImportsAndDeletesTheFile() {
        val file = fixtureFile(doc(minimalAccount()))
        val store = FakeStore()

        val result = DebugSipFixtureImporter.run(file, store)

        assertEquals(FixtureRunResult.Imported(imported = 1, skippedExisting = 0), result)
        assertEquals(listOf("1001"), store.lines.map { it.username })
        assertFalse("fixture must be consumed", file.exists())
    }

    @Test
    fun run_repeatImportIsAFullSkipAndLeavesExistingAccountsUntouched() {
        val store = FakeStore()
        val first = fixtureFile(doc(minimalAccount()))
        assertEquals(FixtureRunResult.Imported(1, 0), DebugSipFixtureImporter.run(first, store))
        val before = store.lines.toList()

        val second = fixtureFile(doc(minimalAccount()))
        assertEquals(FixtureRunResult.Imported(0, 1), DebugSipFixtureImporter.run(second, store))

        assertEquals("no duplicate line may be added", before, store.lines)
        assertFalse(second.exists())
    }

    @Test
    fun run_existingAccountWithSameIdentityIsPreservedNotOverwritten() {
        val existing = SipAccount(
            displayName = "Typed by the user",
            username = "1001",
            password = "user-secret",
            domain = "pbx.lab.example.net",
            port = 5061,
            transport = SipTransport.TLS
        )
        val store = FakeStore(listOf(existing))
        val file = fixtureFile(doc(minimalAccount()))

        assertEquals(FixtureRunResult.Imported(0, 1), DebugSipFixtureImporter.run(file, store))

        assertEquals(listOf(existing), store.lines)
        assertEquals("user-secret", store.lines.single().password)
        assertFalse(file.exists())
    }

    @Test
    fun run_unrelatedExistingAccountsAreKept() {
        val other = SipAccount(
            displayName = "Home",
            username = "2002",
            password = "home-secret",
            domain = "pbx2.lab.example.net"
        )
        val store = FakeStore(listOf(other))
        val file = fixtureFile(doc(minimalAccount()))

        assertEquals(FixtureRunResult.Imported(1, 0), DebugSipFixtureImporter.run(file, store))

        assertEquals(listOf("2002", "1001"), store.lines.map { it.username })
        assertEquals("home-secret", store.lines.first().password)
    }

    @Test
    fun run_noStagedFileIsANoOp() {
        val missing = File(temp.root, "absent.json")
        assertEquals(FixtureRunResult.NoFixture, DebugSipFixtureImporter.run(missing, FakeStore()))
    }

    @Test
    fun run_malformedFixtureIsRejectedAndStillConsumed() {
        val file = fixtureFile("{\"version\": 1, \"accounts\": [{\"username\": \"1001\"")
        val store = FakeStore()

        val result = DebugSipFixtureImporter.run(file, store)

        assertTrue("expected a rejection, was $result", result is FixtureRunResult.Rejected)
        assertTrue(store.lines.isEmpty())
        assertFalse("a rejected fixture must also be consumed", file.exists())
    }

    @Test
    fun run_emptyAndOversizedFilesAreRejectedAndConsumed() {
        val empty = temp.newFile("empty.json").apply { writeText("") }
        assertTrue(DebugSipFixtureImporter.run(empty, FakeStore()) is FixtureRunResult.Rejected)
        assertFalse(empty.exists())

        val oversized = temp.newFile("big.json").apply {
            writeText("{\"version\":1,\"accounts\":[" + " ".repeat(DebugSipFixtureImporter.MAX_FIXTURE_BYTES) + "]}")
        }
        assertTrue(DebugSipFixtureImporter.run(oversized, FakeStore()) is FixtureRunResult.Rejected)
        assertFalse(oversized.exists())
    }

    @Test
    fun run_undecryptableStoreFailsClosedAndKeepsTheFixtureForRetry() {
        val file = fixtureFile(doc(minimalAccount()))
        val store = FakeStore(undecryptable = true)

        assertEquals(FixtureRunResult.SkippedUndecryptableStore, DebugSipFixtureImporter.run(file, store))

        assertTrue("nothing may be written", store.lines.isEmpty())
        assertTrue("fixture must be kept so the operator can retry", file.exists())
    }

    // Issue #591: a save refused by the repository (unreadable store)
    // must fail closed the same way, keeping the fixture for a retry.
    @Test
    fun run_refusedSaveFailsClosedAndKeepsTheFixtureForRetry() {
        val file = fixtureFile(doc(minimalAccount()))
        val store = FakeStore(refuseSaves = true)

        assertEquals(FixtureRunResult.SkippedUndecryptableStore, DebugSipFixtureImporter.run(file, store))

        assertTrue("nothing may be written", store.lines.isEmpty())
        assertTrue("fixture must be kept so the operator can retry", file.exists())
    }

    @Test
    fun rejectionReasons_neverEchoFixtureValues() {
        val secret = "lab-use-only-secret-9f3a"

        val byPort = doc(
            obj("username" to "\"1001\"", "password" to "\"$secret\"", "domain" to "\"pbx.lab.example.net\"", "port" to "0")
        )
        assertFalse(expectRejection(byPort, "port").contains(secret))

        val byJson = "{\"version\": 1, \"accounts\": [{\"password\": \"$secret\""
        assertFalse(expectRejection(byJson).contains(secret))

        val byUsername = doc(
            obj("username" to "\"$secret@pbx.lab.example.net\"", "password" to "\"p\"", "domain" to "\"pbx.lab.example.net\"")
        )
        val reason = expectRejection(byUsername, "username")
        assertFalse(reason.contains(secret))

        val byUnknownKey = expectRejection(
            doc(obj("username" to "\"1001\"", "password" to "\"$secret\"", "domain" to "\"pbx.lab.example.net\"", "synthetic-secret-key-text" to "true")),
            "unsupported key"
        )
        assertFalse(byUnknownKey.contains(secret))
        assertFalse(byUnknownKey.contains("synthetic-secret-key-text"))
    }

    @Test
    fun run_rejectedFileLogsOnlyAValueFreeReason() {
        val secret = "lab-use-only-secret-7c1b"
        val file = fixtureFile(doc(obj("username" to "\"1001\"", "password" to "\"$secret\"", "domain" to "\"pbx.lab.example.net\"", "port" to "0")))

        val result = DebugSipFixtureImporter.run(file, FakeStore())

        val reason = (result as FixtureRunResult.Rejected).reason
        assertFalse(reason.contains(secret))
        assertTrue(reason.contains("accounts[0].port"))
    }

    @Test
    fun parse_tailnetAndTurnRelayFields_mapAndValidateWithoutEchoingSecrets() {
        val text = doc(
            obj(
                "username" to "\"1001\"",
                "password" to "\"lab-use-only-l1\"",
                "domain" to "\"pbx.lab.example.net\"",
                "port" to "5061",
                "transport" to "\"TLS\"",
                "useEmbeddedTailscale" to "true",
                "mediaRelayPolicy" to "\"RELAY_ONLY\"",
                "turnRelayHost" to "\"turn.lab.example.net\"",
                "turnRelayPort" to "443",
                "turnRelayUsername" to "\"turn-user\"",
                "turnRelayPassword" to "\"lab-turn-pass\"",
                "turnRelayRealm" to "\"lab.example.net\""
            )
        )
        val account = SipFixtureParser.parse(text).single().toSipAccount()
        assertTrue(account.useEmbeddedTailscale)
        assertEquals(MediaRelayPolicy.RELAY_ONLY, account.mediaRelayPolicy)
        assertEquals("turn.lab.example.net", account.turnRelayHost)
        assertEquals(443, account.turnRelayPort)
        assertEquals("turn-user", account.turnRelayUsername)
        assertEquals("lab-turn-pass", account.turnRelayPassword)
        assertEquals("lab.example.net", account.turnRelayRealm)

        val badPolicy = doc(
            obj(
                "username" to "\"1001\"",
                "password" to "\"p\"",
                "domain" to "\"pbx.lab.example.net\"",
                "mediaRelayPolicy" to "\"DIRECT_SECRET\""
            )
        )
        val policyReason = expectRejection(badPolicy, "accounts[0].mediaRelayPolicy")
        assertFalse(policyReason.contains("DIRECT_SECRET"))

        val badTurnPort = doc(
            obj(
                "username" to "\"1001\"",
                "password" to "\"p\"",
                "domain" to "\"pbx.lab.example.net\"",
                "turnRelayPort" to "70000"
            )
        )
        expectRejection(badTurnPort, "accounts[0].turnRelayPort")

        val badTurnPw = doc(
            obj(
                "username" to "\"1001\"",
                "password" to "\"p\"",
                "domain" to "\"pbx.lab.example.net\"",
                "turnRelayPassword" to "\"bad\\u0007secret\""
            )
        )
        val pwReason = expectRejection(badTurnPw, "accounts[0].turnRelayPassword")
        assertFalse(pwReason.contains("secret"))

        val defaults = SipFixtureParser.parse(doc(minimalAccount())).single().toSipAccount()
        assertFalse(defaults.useEmbeddedTailscale)
        assertEquals(MediaRelayPolicy.OFF, defaults.mediaRelayPolicy)
        assertEquals("", defaults.turnRelayHost)
        assertNull(defaults.turnRelayPort)
    }
}

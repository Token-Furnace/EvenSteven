package org.evensteven.phone.network

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

/**
 * Fail-closed contract guard for the TLS root pool handed to the embedded
 * tsnet/SIP relay.
 *
 * Background (video 00:06Z, #53 / #503): trusting a lab CA on the Linphone
 * side is not enough. The Go relay terminates/re-originates SIP-over-TLS and
 * builds its own `x509.CertPool`; when that pool is empty or contains only
 * the lab CA, a relay-riding INVITE to a public SIP provider (for example
 * `toronto3.voip.ms`) dies in under a second with
 * `x509: certificate signed by unknown authority`. This guard turns that
 * field regression into a unit-test failure:
 *
 *  - an empty PEM bundle is [ErrorCode.EmptyRootPool];
 *  - a lab-CA-only bundle is [ErrorCode.PublicRootsMissingLabOnly] whenever
 *    public roots are required (public/hybrid relay mode, or any mode with
 *    public SIP providers enabled);
 *  - malformed PEM, private keys smuggled into a trust bundle, non-CA
 *    certificates, expired and not-yet-valid roots are rejected explicitly;
 *  - a lab CA may be APPENDED to public roots ([mergePublicAndOptionalLabPem])
 *    but can never replace them, and public roots always come first.
 *
 * Pure JVM on purpose: Kotlin stdlib + `java.security.cert` only, no Android
 * types, so the same contract runs in a plain JUnit test.
 */
object RelayTlsRootPoolGuard {

    /** Minimum number of distinct healthy public CA roots unless a recognized anchor is present. */
    const val DEFAULT_MIN_PUBLIC_ROOTS: Int = 2

    /**
     * Subject/issuer markers of well-known public roots. A bundle containing
     * one of these is accepted even below [DEFAULT_MIN_PUBLIC_ROOTS]; the
     * marker only recognizes the anchor, it never trusts it by itself.
     */
    val DEFAULT_RECOGNIZED_PUBLIC_ROOT_MARKERS: List<String> = listOf(
        "ISRG Root X1",
        "ISRG Root X2",
        "DigiCert Global Root",
        "GlobalSign Root",
        "USERTrust RSA",
        "USERTrust ECC",
        "Amazon Root CA",
        "Baltimore CyberTrust",
        "DST Root CA",
        "Go Daddy Root",
        "Starfield Root",
        "Entrust Root",
        "Sectigo",
    )

    /**
     * Subject markers of the EvenSteven lab CA. Anything carrying one of
     * these is treated as lab-only, never as a public trust anchor.
     */
    val DEFAULT_LAB_CA_MARKERS: List<String> = listOf(
        "EvenSteven",
        "SIP Lab",
        "Lab CA",
        "sip-lab",
    )

    /** Which kind of relay the root pool is being prepared for. */
    enum class RelayMode {
        /** Relay only reaches public SIP providers: public roots are mandatory. */
        PUBLIC,

        /** Relay reaches public providers and the lab/tailnet PBX: both allowed, public mandatory. */
        HYBRID,

        /** Closed lab relay: a lab CA alone is acceptable unless public providers are enabled. */
        LAB_ONLY,
    }

    /** Stable, user-reportable failure codes. */
    enum class ErrorCode {
        EmptyRootPool,
        PublicRootsMissingLabOnly,
        InsufficientPublicRoots,
        MalformedPem,
        ExpiredRootIncluded,
        NotYetValidRootIncluded,
        NonCaCertificateIncluded,
        PrivateKeyIncluded,
    }

    /**
     * Policy for [validate]. [nowMillis] is injectable so expiry tests never
     * depend on the wall clock.
     */
    data class RootPolicy(
        val mode: RelayMode = RelayMode.PUBLIC,
        val publicSipProvidersEnabled: Boolean = true,
        val minPublicRoots: Int = DEFAULT_MIN_PUBLIC_ROOTS,
        val nowMillis: Long = System.currentTimeMillis(),
        val labCaMarkers: List<String> = DEFAULT_LAB_CA_MARKERS,
        val labCaSha256: Set<String> = emptySet(),
        val recognizedPublicRootMarkers: List<String> = DEFAULT_RECOGNIZED_PUBLIC_ROOT_MARKERS,
    ) {
        init {
            require(minPublicRoots >= 1) { "minPublicRoots must be >= 1" }
        }

        /**
         * Public anchors are required for public/hybrid relay mode always,
         * and for lab-only mode as soon as a public SIP provider is enabled.
         */
        val requiresPublicRoots: Boolean
            get() = mode != RelayMode.LAB_ONLY || publicSipProvidersEnabled
    }

    /** Redaction-safe per-certificate summary: no PEM body, no key material. */
    data class CertificateSummary(
        val subject: String,
        val issuer: String,
        val sha256Fingerprint: String,
        val notBeforeMillis: Long,
        val notAfterMillis: Long,
        val isCa: Boolean,
        val isLabCa: Boolean,
        val isRecognizedPublicRoot: Boolean,
    ) {
        override fun toString(): String =
            "RootCert(subject=$subject, sha256=$sha256Fingerprint, ca=$isCa, lab=$isLabCa, " +
                "recognizedPublic=$isRecognizedPublicRoot)"
    }

    /** One explicit failure; [detail] never contains PEM or key material. */
    data class Error(val code: ErrorCode, val detail: String) {
        override fun toString(): String = "$code: $detail"
    }

    /** Outcome of [validate]. */
    data class ValidationResult(
        val errors: List<Error>,
        val certificates: List<CertificateSummary>,
    ) {
        val accepted: Boolean get() = errors.isEmpty() && certificates.isNotEmpty()
        val errorCodes: Set<ErrorCode> get() = errors.mapTo(LinkedHashSet()) { it.code }

        override fun toString(): String =
            "RelayRootPoolValidation(accepted=$accepted, certCount=${certificates.size}, " +
                "errorCodes=${errorCodes.toList()}, certificates=$certificates)"
    }

    /** A block dropped by [mergePublicAndOptionalLabPem]; never carries its body. */
    data class RejectedBlock(
        val blockIndex: Int,
        val label: String,
        val code: ErrorCode,
        val detail: String,
    ) {
        override fun toString(): String = "RejectedBlock(#$blockIndex, $label, $code: $detail)"
    }

    /** Outcome of [mergePublicAndOptionalLabPem]. */
    data class MergeResult(
        val mergedPem: String,
        val certificates: List<CertificateSummary>,
        val rejected: List<RejectedBlock>,
        val duplicatesDropped: Int,
        val errors: List<Error>,
    ) {
        val accepted: Boolean get() = errors.isEmpty() && mergedPem.isNotEmpty()
        val errorCodes: Set<ErrorCode> get() = errors.mapTo(LinkedHashSet()) { it.code }

        override fun toString(): String =
            "RelayRootPoolMerge(accepted=$accepted, certCount=${certificates.size}, " +
                "duplicatesDropped=$duplicatesDropped, rejected=${rejected.map { it.code }}, " +
                "errorCodes=${errorCodes.toList()}, certificates=$certificates)"
    }

    // ------------------------------------------------------------------ validate

    /**
     * Validates [pem] (concatenated roots allowed) against [policy].
     *
     * Fails closed: every problem is reported, [ValidationResult.accepted] is
     * true only when there is at least one certificate and no error.
     */
    fun validate(pem: String, policy: RootPolicy = RootPolicy()): ValidationResult {
        val parsed = parseBundle(pem)
        val errors = mutableListOf<Error>()

        if (parsed.privateKeyBlocks.isNotEmpty()) {
            errors += Error(
                ErrorCode.PrivateKeyIncluded,
                "${parsed.privateKeyBlocks.size} private-key PEM block(s) supplied as trust anchors; " +
                    "private keys are never accepted in a root pool",
            )
        }
        errors += parsed.malformed.map { it.toError() }

        val certificates = parsed.certificates.map { summarize(it, policy) }
        if (certificates.isEmpty() && errors.isEmpty()) {
            errors += Error(ErrorCode.EmptyRootPool, "no X.509 certificate found in the relay root pool")
        }

        val perCertificateErrors = mutableListOf<Error>()
        val nonCa = certificates.count { !it.isCa }
        if (nonCa > 0) {
            perCertificateErrors += Error(
                ErrorCode.NonCaCertificateIncluded,
                "$nonCa certificate(s) without CA basicConstraints (basicConstraints < 0)",
            )
        }
        val expired = certificates.count { it.notAfterMillis < policy.nowMillis }
        if (expired > 0) {
            perCertificateErrors += Error(
                ErrorCode.ExpiredRootIncluded,
                "$expired certificate(s) expired before ${policy.nowMillis}",
            )
        }
        val notYetValid = certificates.count { it.notBeforeMillis > policy.nowMillis }
        if (notYetValid > 0) {
            perCertificateErrors += Error(
                ErrorCode.NotYetValidRootIncluded,
                "$notYetValid certificate(s) not valid yet at ${policy.nowMillis}",
            )
        }
        errors += perCertificateErrors

        // The public/lab invariant is only judged on an otherwise healthy pool:
        // a bad bundle is already rejected by the per-certificate errors above.
        if (perCertificateErrors.isEmpty() && certificates.isNotEmpty() && policy.requiresPublicRoots) {
            val healthy = certificates.filter { it.isCa }
            val publicRoots = healthy.filter { !it.isLabCa }.distinctBy { it.sha256Fingerprint }
            val labRoots = healthy.filter { it.isLabCa }.distinctBy { it.sha256Fingerprint }
            if (publicRoots.isEmpty()) {
                errors += Error(
                    ErrorCode.PublicRootsMissingLabOnly,
                    if (labRoots.isNotEmpty()) {
                        "root pool contains only lab CA(s) (${labRoots.size}); public roots are required " +
                            "for ${policy.mode} relay mode"
                    } else {
                        "root pool contains no public CA; public roots are required for ${policy.mode} relay mode"
                    },
                )
            } else if (publicRoots.size < policy.minPublicRoots &&
                publicRoots.none { it.isRecognizedPublicRoot }
            ) {
                errors += Error(
                    ErrorCode.InsufficientPublicRoots,
                    "only ${publicRoots.size} distinct public root(s); need at least " +
                        "${policy.minPublicRoots} or a recognized public anchor",
                )
            }
        }

        return ValidationResult(
            errors = errors.distinctBy { it.code to it.detail },
            certificates = certificates,
        )
    }

    // --------------------------------------------------------------------- merge

    /**
     * Deterministically merges [publicPem] with the optional [optionalLabPem]:
     * valid X.509 CA certificates are deduplicated by SHA-256, public roots are
     * emitted first, then the lab CA(s). Malformed, non-CA, expired,
     * not-yet-valid or private-key blocks are rejected and the merge fails
     * closed with [MergeResult.mergedPem] empty -- a `PRIVATE KEY` block can
     * never end up in the trust bundle.
     *
     * An empty/blank [optionalLabPem] is fine. The merged pool must contain at
     * least one public (non-lab) CA, otherwise [ErrorCode.PublicRootsMissingLabOnly]
     * is reported even when lab certificates parsed.
     */
    fun mergePublicAndOptionalLabPem(
        publicPem: String,
        optionalLabPem: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): MergeResult {
        val policy = RootPolicy(nowMillis = nowMillis)
        val publicParsed = parseBundle(publicPem)
        val labParsed = parseBundle(optionalLabPem)

        val errors = mutableListOf<Error>()
        val rejected = mutableListOf<RejectedBlock>()

        fun collectParseIssues(parsed: ParsedBundle, source: String) {
            parsed.malformed.forEach {
                errors += it.toError()
                rejected += RejectedBlock(it.blockIndex, it.label, it.code, it.detail)
            }
            parsed.privateKeyBlocks.forEach { block ->
                errors += Error(
                    ErrorCode.PrivateKeyIncluded,
                    "$source PEM block #${block.blockIndex} is '${block.label}'; private key material " +
                        "is never accepted in a trust bundle",
                )
                rejected += RejectedBlock(
                    block.blockIndex,
                    block.label,
                    ErrorCode.PrivateKeyIncluded,
                    "private key material is never accepted in a trust bundle",
                )
            }
        }

        collectParseIssues(publicParsed, "public")
        collectParseIssues(labParsed, "lab")

        val valid = mutableListOf<ClassifiedCert>()
        fun collectCertificates(parsed: ParsedBundle, source: String) {
            parsed.certificates.forEach { parsedCert ->
                val summary = summarize(parsedCert, policy)
                val code = when {
                    !summary.isCa -> ErrorCode.NonCaCertificateIncluded
                    summary.notAfterMillis < policy.nowMillis -> ErrorCode.ExpiredRootIncluded
                    summary.notBeforeMillis > policy.nowMillis -> ErrorCode.NotYetValidRootIncluded
                    else -> null
                }
                if (code == null) {
                    valid += ClassifiedCert(parsedCert, summary.isLabCa)
                } else {
                    val detail = when (code) {
                        ErrorCode.NonCaCertificateIncluded ->
                            "certificate #${parsedCert.blockIndex} has no CA basicConstraints"
                        ErrorCode.ExpiredRootIncluded ->
                            "certificate #${parsedCert.blockIndex} expired before ${policy.nowMillis}"
                        else ->
                            "certificate #${parsedCert.blockIndex} is not valid yet at ${policy.nowMillis}"
                    }
                    errors += Error(code, "$source $detail")
                    rejected += RejectedBlock(parsedCert.blockIndex, "CERTIFICATE", code, detail)
                }
            }
        }

        collectCertificates(publicParsed, "public")
        collectCertificates(labParsed, "lab")

        // Deterministic order: public roots first (input order), then lab roots
        // (input order), deduplicated by SHA-256 of the DER certificate.
        val ordered = mutableListOf<ParsedCert>()
        val seen = HashSet<String>()
        var duplicates = 0
        (valid.filter { !it.isLab } + valid.filter { it.isLab }).forEach { classified ->
            if (seen.add(classified.parsed.sha256)) {
                ordered += classified.parsed
            } else {
                duplicates++
            }
        }

        if (valid.isEmpty()) {
            if (errors.isEmpty()) {
                errors += Error(ErrorCode.EmptyRootPool, "no X.509 CA certificate to merge")
            }
        } else if (valid.none { !it.isLab }) {
            errors += Error(
                ErrorCode.PublicRootsMissingLabOnly,
                "merged root pool would contain no public CA; the lab CA is append-only and can " +
                    "never replace public roots",
            )
        }

        val distinctErrors = errors.distinctBy { it.code to it.detail }
        val mergedPem = if (distinctErrors.isEmpty()) {
            ordered.joinToString(separator = "") { encodePem(it.cert.encoded) }
        } else {
            ""
        }

        return MergeResult(
            mergedPem = mergedPem,
            certificates = ordered.map { summarize(it, policy) },
            rejected = rejected,
            duplicatesDropped = duplicates,
            errors = distinctErrors,
        )
    }

    // ------------------------------------------------------------------ internals

    private data class ParsedCert(
        val cert: X509Certificate,
        val sha256: String,
        val blockIndex: Int,
    )

    private data class ClassifiedCert(val parsed: ParsedCert, val isLab: Boolean)

    private data class PrivateKeyBlock(val blockIndex: Int, val label: String)

    private data class PemIssue(
        val blockIndex: Int,
        val label: String,
        val code: ErrorCode,
        val detail: String,
    ) {
        fun toError(): Error = Error(code, detail)
    }

    private data class ParsedBundle(
        val certificates: List<ParsedCert>,
        val malformed: List<PemIssue>,
        val privateKeyBlocks: List<PrivateKeyBlock>,
    )

    private fun isLabCa(parsedCert: ParsedCert, policy: RootPolicy): Boolean {
        if (policy.labCaSha256.any { it.equals(parsedCert.sha256, ignoreCase = true) }) return true
        val subject = parsedCert.cert.subjectX500Principal.name
        val issuer = parsedCert.cert.issuerX500Principal.name
        return policy.labCaMarkers.any { marker ->
            subject.contains(marker, ignoreCase = true) || issuer.contains(marker, ignoreCase = true)
        }
    }

    private fun summarize(parsedCert: ParsedCert, policy: RootPolicy): CertificateSummary {
        val cert = parsedCert.cert
        val subject = cert.subjectX500Principal.name
        val issuer = cert.issuerX500Principal.name
        val isLab = isLabCa(parsedCert, policy)
        val recognizedPublic = !isLab && policy.recognizedPublicRootMarkers.any { marker ->
            subject.contains(marker, ignoreCase = true)
        }
        return CertificateSummary(
            subject = subject,
            issuer = issuer,
            sha256Fingerprint = parsedCert.sha256,
            notBeforeMillis = cert.notBefore.time,
            notAfterMillis = cert.notAfter.time,
            isCa = cert.basicConstraints >= 0,
            isLabCa = isLab,
            isRecognizedPublicRoot = recognizedPublic,
        )
    }

    private fun parseBundle(pem: String): ParsedBundle {
        val certificates = mutableListOf<ParsedCert>()
        val malformed = mutableListOf<PemIssue>()
        val privateKeyBlocks = mutableListOf<PrivateKeyBlock>()
        val factory = CertificateFactory.getInstance("X.509")

        val lines = pem.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        var index = 0
        var blockIndex = 0
        while (index < lines.size) {
            val line = lines[index].trim()
            if (!line.startsWith(BEGIN_PREFIX)) {
                index++
                continue
            }
            val label = line.removePrefix(BEGIN_PREFIX).removeSuffix("-----").trim()
            val endMarker = "-----END $label-----"
            val body = StringBuilder()
            var cursor = index + 1
            var closed = false
            var nestedBegin = false
            while (cursor < lines.size) {
                val candidate = lines[cursor].trim()
                if (candidate == endMarker) {
                    closed = true
                    break
                }
                if (candidate.startsWith(BEGIN_PREFIX)) {
                    nestedBegin = true
                    break
                }
                body.append(candidate)
                cursor++
            }
            blockIndex++
            if (!closed) {
                val reason = if (nestedBegin) {
                    "PEM block #$blockIndex ($label) is not terminated before the next block"
                } else {
                    "PEM block #$blockIndex ($label) has no END marker"
                }
                malformed += PemIssue(blockIndex, label, ErrorCode.MalformedPem, reason)
                index = cursor
                continue
            }
            when {
                label.contains("PRIVATE KEY") ->
                    privateKeyBlocks += PrivateKeyBlock(blockIndex, label)

                label == "CERTIFICATE" || label == "X509 CERTIFICATE" -> {
                    val der = try {
                        Base64.getDecoder().decode(body.toString())
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                    if (der == null) {
                        malformed += PemIssue(
                            blockIndex,
                            label,
                            ErrorCode.MalformedPem,
                            "PEM block #$blockIndex ($label) has invalid base64",
                        )
                    } else {
                        val cert = try {
                            factory.generateCertificate(ByteArrayInputStream(der)) as? X509Certificate
                        } catch (_: Exception) {
                            null
                        }
                        if (cert == null) {
                            malformed += PemIssue(
                                blockIndex,
                                label,
                                ErrorCode.MalformedPem,
                                "PEM block #$blockIndex ($label) is not a parseable X.509 certificate",
                            )
                        } else {
                            certificates += ParsedCert(
                                cert = cert,
                                sha256 = sha256Hex(cert.encoded),
                                blockIndex = blockIndex,
                            )
                        }
                    }
                }

                // Other blocks (PUBLIC KEY, EC PARAMETERS, ...) are not trust
                // anchors and are ignored rather than echoed.
            }
            index = cursor + 1
        }
        return ParsedBundle(certificates, malformed, privateKeyBlocks)
    }

    private fun encodePem(der: ByteArray): String {
        val base64 = Base64.getMimeEncoder(64, "\n".toByteArray(Charsets.US_ASCII))
            .encodeToString(der)
        return "-----BEGIN CERTIFICATE-----\n$base64\n-----END CERTIFICATE-----\n"
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            out.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
        return out.toString()
    }

    private const val BEGIN_PREFIX = "-----BEGIN "
    private const val HEX = "0123456789abcdef"
}

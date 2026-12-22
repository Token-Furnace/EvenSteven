package org.evensteven.phone.lab

import java.io.File
import java.util.Locale

/**
 * #845: one accepted lab audio session for a SIP account.
 *
 * [sourcePath] replaces the microphone for that account's next SIP call
 * (the engine's real file-capture mechanism, never an acoustic loopback)
 * and [recordPath], when set, receives the far-end (downlink) audio as WAV.
 * Both paths are canonical absolute paths under the app's files dir,
 * validated by [LabAudioGate]; nothing here talks to Android or the SDK.
 */
data class LabAudioConfig(
    val accountId: String,
    val sourcePath: String,
    val loop: Boolean,
    val recordPath: String?,
)

/**
 * #845: one provisioned SIP account as the lab gate sees it. [username] is
 * the SIP user (not the auth secret) so an adb harness can address an
 * account without first hunting for its generated UUID; ids stay the
 * canonical key.
 */
data class LabAccountRef(val id: String, val username: String)

/**
 * #845: the only destination lab file audio may feed. The PBX echo test
 * (600) is the one call that exercises both file directions safely; every
 * other call keeps the real microphone and speaker.
 */
const val LAB_ECHO_TEST_NUMBER = "600"

/** Why one call may not run in lab file mode. Names are safe to log. */
enum class LabAudioCallRefusal {
    /** Incoming calls are never file-fed: no auto-answer, normal ring/mic path. */
    INCOMING,
    /** Only the PBX echo test exercises file-to-file audio safely. */
    TARGET_NOT_ECHO,
}

/** #845: one SDK mutation when applying a lab session. */
enum class LabAudioStep { USE_FILES, PLAY_FILE, RECORD_FILE }

/** #845: the point in a call's life when a step may be applied. */
enum class LabAudioStage { CALL_CREATED, STREAM_RUNNING }

/**
 * #845: ordered SDK steps for a lab session, split by what the SDK can
 * safely take at that moment.
 *
 * `Core.setUseFiles(true)` only swaps soundcard pointers, and
 * `Core.setPlayFile()` is guarded twice (`linphonecore.c:7549` requires
 * `MSStreamStarted`, and `audio_stream_play` checks `soundread`), so both
 * are safe as soon as the call object exists. `Core.setRecordFile()` is
 * NOT: `linphonecore.c:7558` calls `audio_stream_record()` for any existing
 * call stream, and `audiostream.c:2023` dereferences the stream's
 * `soundwrite` filter, which only `audio_stream_start_full()` creates. So
 * RECORD_FILE waits for STREAM_RUNNING (tombstone: `ms_filter_get_id` <-
 * `audio_stream_record` <- `CoreImpl_setRecordFile`).
 *
 * PLAY_FILE repeats at STREAM_RUNNING: early media can detach the source.
 */
fun labAudioSteps(stage: LabAudioStage, recordPath: String?): List<LabAudioStep> = when (stage) {
    LabAudioStage.CALL_CREATED -> listOf(LabAudioStep.USE_FILES, LabAudioStep.PLAY_FILE)
    LabAudioStage.STREAM_RUNNING -> buildList {
        add(LabAudioStep.PLAY_FILE)
        if (recordPath != null) add(LabAudioStep.RECORD_FILE)
    }
}

private val LAB_AUDIO_SDK_TOKENS =
    listOf("MSFilePlayer", "MSVolume", "MSResourceFile", "to mic gain", "wav header")
private val LAB_AUDIO_SDK_PRIVATE =
    Regex("""@|\bsips?:|\btel:|\b\d{1,3}(\.\d{1,3}){3}\b""", RegexOption.IGNORE_CASE)
private val LAB_AUDIO_SDK_DIR = Regex("""/(?:[^/\s]+/)+""")
private const val LAB_AUDIO_SDK_MAX = 300

/**
 * #845 diagnosis: the SDK log lines about the file player and the volume
 * filter, or null for every other line. Anything with an address is dropped,
 * and file paths are cut to the file name.
 */
fun labAudioSdkDiagLine(text: String): String? {
    if (LAB_AUDIO_SDK_TOKENS.none { it in text }) return null
    if (LAB_AUDIO_SDK_PRIVATE.containsMatchIn(text)) return null
    return text.replace(LAB_AUDIO_SDK_DIR, "").replace('\n', ' ').take(LAB_AUDIO_SDK_MAX)
}

/** Why a lab audio command was refused. Names are safe to log. */
enum class LabAudioRejection {
    /** Release/user build: the whole feature is debug-only. */
    DEBUG_ONLY,
    ACCOUNT_BLANK,
    /** Selector names no provisioned SIP account (a SIM/cellular id can never match). */
    ACCOUNT_UNKNOWN,
    /** Several accounts share the username selector; refuse instead of picking one. */
    ACCOUNT_AMBIGUOUS,
    SOURCE_BLANK,
    /** Source path is not a plain file inside the app files dir (traversal, symlink out, sibling prefix). */
    SOURCE_OUTSIDE_FILES_DIR,
    SOURCE_MISSING,
    /** The SDK file player reads PCM WAV; any other extension would be played as raw PCM. */
    SOURCE_UNSUPPORTED_FORMAT,
    /** Record path is not inside the app files dir. */
    RECORD_OUTSIDE_FILES_DIR,
    /** The SDK file recorder writes WAV only. */
    RECORD_UNSUPPORTED_FORMAT,
    RECORD_EQUALS_SOURCE,
}

sealed interface LabAudioCommandResult {
    data class Accepted(val config: LabAudioConfig) : LabAudioCommandResult
    data class Rejected(val reason: LabAudioRejection) : LabAudioCommandResult
}

/**
 * #845 lab-only file audio gate: pure decisions, no Android, no SDK.
 *
 * The feature is gated twice: the app must be a DEBUG build and the target
 * must be a provisioned SIP account explicitly configured over adb. SIM /
 * cellular calls never reach a SIP engine, so an account selector that is
 * not one of the provisioned SIP accounts (for example a `cell_...` call
 * id) is refused here as [LabAudioRejection.ACCOUNT_UNKNOWN].
 */
object LabAudioGate {

    private val SOURCE_EXTENSIONS = setOf("wav")
    private const val RECORD_EXTENSION = "wav"

    /**
     * Resolves an adb selector to exactly one account id: an exact id wins,
     * else a unique case-insensitive username match. Null when blank,
     * unknown or ambiguous.
     */
    fun resolveAccountId(selector: String, accounts: List<LabAccountRef>): String? {
        val wanted = selector.trim()
        if (wanted.isEmpty()) return null
        accounts.firstOrNull { it.id == wanted }?.let { return it.id }
        val byUsername = accounts.filter { it.username.equals(wanted, ignoreCase = true) }
        return byUsername.singleOrNull()?.id
    }

    /**
     * #845 call-eligibility rule: lab file audio runs on OUTGOING calls to
     * the PBX echo test only. Incoming calls and every other number are
     * refused and keep the normal microphone and speaker. Pure so the
     * engine's guard matrix is unit-tested without Android or the SDK.
     */
    fun callRefusal(incoming: Boolean, targetUser: String?): LabAudioCallRefusal? = when {
        incoming -> LabAudioCallRefusal.INCOMING
        normalizeEchoTarget(targetUser) != LAB_ECHO_TEST_NUMBER -> LabAudioCallRefusal.TARGET_NOT_ECHO
        else -> null
    }

    /**
     * Echo-test comparison: trim, drop whitespace and one leading '+'. So
     * `"600"`, `" 600 "`, `"6 00"` and `"+600"` match; `"+1600..."` becomes
     * `"1600..."`, `"601"`, `"6001"`, an empty target and a full SIP URI
     * (`sip:600@...`, user part `600` is resolved before this on the engine
     * path) are refused.
     */
    fun normalizeEchoTarget(raw: String?): String =
        raw.orEmpty().trim().filterNot { it.isWhitespace() }.removePrefix("+")

    /**
     * Validates one LAB_SET_AUDIO command. [filesDir] is the only allowed
     * root; [accounts] are the currently provisioned SIP accounts.
     */
    fun validate(
        debugBuild: Boolean,
        filesDir: File,
        accounts: List<LabAccountRef>,
        accountSelector: String,
        sourcePath: String,
        loop: Boolean,
        recordPath: String?,
    ): LabAudioCommandResult {
        if (!debugBuild) return LabAudioCommandResult.Rejected(LabAudioRejection.DEBUG_ONLY)
        val accountId = resolveAccountId(accountSelector, accounts)
            ?: return LabAudioCommandResult.Rejected(accountRejection(accountSelector, accounts))
        val source = pathInside(filesDir, sourcePath)
            ?: return LabAudioCommandResult.Rejected(
                if (sourcePath.isBlank()) LabAudioRejection.SOURCE_BLANK
                else LabAudioRejection.SOURCE_OUTSIDE_FILES_DIR
            )
        if (!source.isFile) return LabAudioCommandResult.Rejected(LabAudioRejection.SOURCE_MISSING)
        if (source.extension.lowercase(Locale.ROOT) !in SOURCE_EXTENSIONS) {
            return LabAudioCommandResult.Rejected(LabAudioRejection.SOURCE_UNSUPPORTED_FORMAT)
        }
        val record = recordPath?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            val file = pathInside(filesDir, raw)
                ?: return LabAudioCommandResult.Rejected(LabAudioRejection.RECORD_OUTSIDE_FILES_DIR)
            if (file.extension.lowercase(Locale.ROOT) != RECORD_EXTENSION) {
                return LabAudioCommandResult.Rejected(LabAudioRejection.RECORD_UNSUPPORTED_FORMAT)
            }
            if (file == source) return LabAudioCommandResult.Rejected(LabAudioRejection.RECORD_EQUALS_SOURCE)
            file.path
        }
        return LabAudioCommandResult.Accepted(
            LabAudioConfig(
                accountId = accountId,
                sourcePath = source.path,
                loop = loop,
                recordPath = record,
            )
        )
    }

    private fun accountRejection(
        selector: String,
        accounts: List<LabAccountRef>,
    ): LabAudioRejection {
        if (selector.trim().isEmpty()) return LabAudioRejection.ACCOUNT_BLANK
        val wanted = selector.trim()
        val byUsername = accounts.filter { it.username.equals(wanted, ignoreCase = true) }
        return if (byUsername.size > 1) LabAudioRejection.ACCOUNT_AMBIGUOUS
        else LabAudioRejection.ACCOUNT_UNKNOWN
    }

    /**
     * Canonical file for [path] only when it is strictly inside [root]:
     * `..` traversal, symlinks escaping the root and sibling prefixes
     * (`/files-evil` next to `/files`) all resolve outside and are refused.
     */
    fun pathInside(root: File, path: String): File? {
        if (path.isBlank()) return null
        return runCatching {
            val canonicalRoot = root.canonicalFile
            val candidate = File(path).canonicalFile
            if (candidate.path.startsWith(canonicalRoot.path + File.separator)) candidate else null
        }.getOrNull()
    }
}

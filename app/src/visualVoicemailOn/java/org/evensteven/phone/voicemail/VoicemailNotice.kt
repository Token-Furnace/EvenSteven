package org.evensteven.phone.voicemail

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.evensteven.phone.R

/** What the notice remembers between two looks at the mailbox, by [SavedVoicemail.key]. Null: never looked. */
internal data class NoticeMemory(val known: Set<String>? = null, val showing: Set<String> = emptySet())

/** [fresh] is true when somebody left a message since the last look: only then may the phone make a sound. */
internal data class NoticeStep(val memory: NoticeMemory, val messages: List<SavedVoicemail>, val fresh: Boolean)

/**
 * Decides what the notice shows. Only messages that arrived after setup count, each once: a restart, another
 * sync or a move to the other server is no news. One that is heard or deleted, here or elsewhere, leaves it.
 */
internal fun noticeStep(memory: NoticeMemory, state: VoicemailState, screenOpen: Boolean, dismissed: Boolean): NoticeStep {
    if (state.phase == VoicemailPhase.OFF) return NoticeStep(NoticeMemory(), emptyList(), false)
    // A half-finished listing is no reason to add or take away anything.
    if (state.syncing || state.lastSyncAtMs == 0L) {
        return NoticeStep(memory, state.messages.filter { it.key in memory.showing }, false)
    }
    val unheard = state.messages.filter { !it.heard && it.uid !in state.pendingDelete }
    val arrived = if (memory.known == null) emptyList() else unheard.filter { it.key !in memory.known }
    val before = if (dismissed) emptySet() else memory.showing
    val show = if (screenOpen) emptyList() else unheard.filter { it.key in before || it in arrived }
    return NoticeStep(
        NoticeMemory(state.messages.mapTo(mutableSetOf()) { it.key }, show.mapTo(mutableSetOf()) { it.key }),
        show,
        fresh = !screenOpen && arrived.isNotEmpty(),
    )
}

/**
 * One notice for all new messages (#1471): caller and the first words, or how many there are. On a locked
 * screen it says only that there is a new voicemail. Android decides about sound and Do Not Disturb.
 */
class VoicemailNotice internal constructor(private val app: Context, private val store: VoicemailStore) {
    private val manager = app.getSystemService(NotificationManager::class.java)
    private var shown: Pair<List<String>, String>? = null
    private var screenOpen = false

    internal fun start(transcripts: VoicemailTranscripts, scope: CoroutineScope) {
        scope.launch {
            combine(store.state, transcripts.state) { state, texts -> state to texts }
                .collect { (state, texts) -> look(state, texts) }
        }
    }

    /** Whoever looks at the list needs no notice about it. */
    fun screen(open: Boolean) = synchronized(this) {
        screenOpen = open
        if (open) look(store.state.value, emptyMap())
    }

    private fun look(state: VoicemailState, texts: Map<String, VoicemailTranscript>) {
        synchronized(this) {
            val memory = store.notice
            // Swiped away, or gone with a restart of the phone: it does not come back when the text is ready.
            val dismissed = memory.showing.isNotEmpty() && manager.activeNotifications.none { it.id == ID }
            val step = noticeStep(memory, state, screenOpen, dismissed)
            if (step.memory != memory) store.notice = step.memory
            val first = step.messages.firstOrNull()
            if (first == null) {
                shown = null
                if (memory.showing.isNotEmpty()) manager.cancel(ID)
                return
            }
            val words = first.audioFile?.let(texts::get)?.takeIf { it.status == TranscriptStatus.TEXT }?.text.orEmpty()
            val now = step.messages.map { it.key } to words
            if (now == shown && !step.fresh) return
            // The words are only added; a restart, which has not read them yet, does not take them away.
            if (!step.fresh && words.isEmpty() && shown == null) return
            shown = now
            post(step.messages, first, words, step.fresh)
        }
    }

    @SuppressLint("MissingPermission")
    private fun post(messages: List<SavedVoicemail>, first: SavedVoicemail, words: String, alert: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, app.getString(R.string.vvm_title), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val caller = first.caller?.let { lookUpCaller(app, it, store.state.value.subscriptionId) } ?: VoicemailCaller()
        val name = caller.name ?: caller.number ?: app.getString(R.string.vvm_unknown_caller)
        val several = messages.size > 1
        val open = Intent(app, VoicemailActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (!several) open.putExtra(VoicemailActivity.EXTRA_OPEN, first.key)
        manager.notify(
            ID,
            builder()
                .setContentTitle(if (several) app.getString(R.string.vvm_notice_several, messages.size) else app.getString(R.string.vvm_notice_from, name))
                .setContentText(if (several) name else words)
                .setStyle(NotificationCompat.BigTextStyle().bigText(if (several) "$name\n$words".trim() else words))
                .setWhen(first.receivedAtMs).setShowWhen(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(builder().build())
                .setSilent(!alert)
                .setContentIntent(PendingIntent.getActivity(app, ID, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                .build(),
        )
    }

    private fun builder() = NotificationCompat.Builder(app, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_notify_voicemail)
        .setContentTitle(app.getString(R.string.vvm_notice_locked))
        .setCategory(Notification.CATEGORY_MESSAGE)
        .setAutoCancel(true)

    private companion object {
        const val CHANNEL = "voicemail"
        const val ID = 1471
    }
}

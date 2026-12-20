package org.evensteven.phone.ui.messages

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.evensteven.phone.sms.CarrierSmsHistoryHolder
import org.evensteven.smsprovider.InboundMmsRecord
import org.evensteven.smsprovider.InboundMmsTransferState

/**
 * Cards for one `mms:` thread's registry records (issue #42 residual
 * Messages wiring, proof flavor).
 *
 * Every record renders one [MmsMessageCard] driven by its own
 * [MmsMessageUiState] lineage, keyed by (subscriptionId, transactionId) so
 * a record's user state survives list reshuffles. Content comes only
 * through the [CarrierSmsHistorySupport] seam — never a provider read,
 * never [MmsLive] rows — and the host's refresh tick drives re-sync when
 * a download/cancel settled (read in composition below, bumped on main
 * after every IO completion). Release builds find no impl behind the
 * holder, so the host renders nothing there.
 */
@Composable
fun MmsCardHost(threadKey: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    // Observed refresh tick: reading it during composition (val tick =
    // refreshTick) subscribes this host, so bumping it on main after IO
    // schedules a recomposition deterministically — Download/Retry/Cancel/
    // Dismiss IO completions re-sync even when nothing else invalidates
    // (Cancel writes no state before its IO).
    val refreshTickState = remember { mutableIntStateOf(0) }
    var refreshTick by refreshTickState
    val tick = refreshTick
    val records = remember(threadKey, tick, CarrierSmsHistoryHolder.mmsVersion()) {
        CarrierSmsHistoryHolder.mmsThreadRecords(context, threadKey)
    }
    // Role gate read once per host recomposition (binder IPC), hoisted out of
    // the per-record composable; per-record gate reads during composition removed.
    val held = CarrierSmsHistoryHolder.mmsAccessHeld(context)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .testTag("mms_card_host"),
    ) {
        records.forEach { record ->
            MmsCardHostRecord(record = record, held = held, refreshTickState = refreshTickState)
        }
    }
}

@Composable
private fun MmsCardHostRecord(
    record: InboundMmsRecord,
    held: Boolean,
    refreshTickState: MutableIntState,
) {
    val context = LocalContext.current
    var refreshTick by refreshTickState
    val sub = record.message.subscriptionId
    val tid = record.message.transactionId
    // One lineage per record identity: stable across list reshuffles and
    // re-syncs, fresh for a new (subscription, transaction) pair.
    var lineage by remember(sub, tid) { mutableStateOf(MmsMessageUiState.from(record)) }
    val scope = rememberCoroutineScope()

    // Fold the record's settled transfer state into the lineage exactly once
    // per change; the reducer no-ops wrong-state events, so re-running this
    // after a refresh is safe and never loops.
    val syncEvent = MmsCardHostLogic.syncEventFor(lineage, record)
    LaunchedEffect(syncEvent, CarrierSmsHistoryHolder.mmsVersion()) {
        val event = syncEvent ?: return@LaunchedEffect
        val step = MmsMessageUiReducer.reduce(lineage, event)
        lineage = step.state
        if (step.effect == MmsMessageUiEffect.RELEASE_TEMP) {
            withContext(Dispatchers.IO) {
                CarrierSmsHistoryHolder.mmsReleaseTemp(context, sub, tid)
            }
        }
    }

    // Role loss while the sheet is open: dispatch RoleLost and perform the
    // RELEASE_TEMP effect through the seam when the reducer emits it. The
    // release itself is deliberately not gate-checked on the impl side.
    // [lineage] in the keys keeps the capture fresh across user actions, so
    // a loss racing a dismiss cannot resurrect a dismissed card. [held] is
    // the hoisted host read; the effect's behaviour is unchanged.
    LaunchedEffect(held, lineage) {
        if (held) return@LaunchedEffect
        val step = MmsMessageUiReducer.reduce(lineage, MmsMessageUiEvent.RoleLost)
        lineage = step.state
        if (step.effect == MmsMessageUiEffect.RELEASE_TEMP) {
            withContext(Dispatchers.IO) {
                CarrierSmsHistoryHolder.mmsReleaseTemp(context, sub, tid)
            }
            refreshTick++
        }
    }

    val text = MmsCardHostLogic.mmsTextOf(record.message)
    val firstImageSeq = MmsCardHostLogic.mmsFirstImageSequence(record.message)
    // Retained picture bytes remembered per what they depend on: no fresh
    // copyOf() (and no re-decode downstream) on every recomposition while
    // the record stays READY with the same retained bytes.
    val picture = remember(record.transferState, record.retainedByteCount, firstImageSeq) {
        if (record.transferState == InboundMmsTransferState.READY) {
            firstImageSeq?.let { sequence -> record.bytesForSequence(sequence) }
        } else {
            null
        }
    }

    MmsMessageCard(
        state = lineage,
        onDownload = {
            val step = MmsMessageUiReducer.reduce(lineage, MmsMessageUiEvent.DownloadNow)
            lineage = step.state
            if (step.effect == MmsMessageUiEffect.START_DOWNLOAD) {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        CarrierSmsHistoryHolder.mmsDownload(context, sub, tid)
                    }
                    withContext(Dispatchers.Main) { refreshTick++ }
                }
            }
        },
        onCancel = {
            scope.launch {
                withContext(Dispatchers.IO) {
                    CarrierSmsHistoryHolder.mmsCancel(context, sub, tid)
                }
                withContext(Dispatchers.Main) { refreshTick++ }
            }
        },
        onRetry = {
            val step = MmsMessageUiReducer.reduce(lineage, MmsMessageUiEvent.Retry)
            lineage = step.state
            if (step.effect == MmsMessageUiEffect.START_DOWNLOAD) {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        CarrierSmsHistoryHolder.mmsDownload(context, sub, tid)
                    }
                    withContext(Dispatchers.Main) { refreshTick++ }
                }
            }
        },
        onDismiss = {
            val step = MmsMessageUiReducer.reduce(lineage, MmsMessageUiEvent.Dismiss)
            lineage = step.state
            if (step.effect == MmsMessageUiEffect.RELEASE_TEMP) {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        CarrierSmsHistoryHolder.mmsReleaseTemp(context, sub, tid)
                    }
                    withContext(Dispatchers.Main) { refreshTick++ }
                }
            }
        },
        text = text,
        picture = picture,
    )
}

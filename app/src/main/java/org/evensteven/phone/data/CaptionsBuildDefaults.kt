package org.evensteven.phone.data

import org.evensteven.phone.BuildConfig

/**
 * #834: build-type default of the captions toggle.
 *
 * Kept OUT of [SettingsRepository] on purpose: the #624 event-stream gate guard
 * (`scripts/check_event_stream_gate.py`) forbids any build-type term in that
 * file, because the event stream's own master switch is runtime-only. This is a
 * different feature's default, so it lives here and is read as a plain value.
 *
 * Lab/debug builds (es-ship builds `assembleDebug`) default captions ON so
 * acceptance can run without flipping a switch; release builds default OFF
 * until acceptance signs off. The experimental CPU route is off by default in
 * both (see [SettingsRepository]).
 */
internal object CaptionsBuildDefaults {
    val enabled: Boolean = BuildConfig.DEBUG
}

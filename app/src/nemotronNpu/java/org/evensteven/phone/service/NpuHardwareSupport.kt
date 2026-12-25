package org.evensteven.phone.service

import android.content.Context
import org.evensteven.phone.service.npu.DeviceNpuCaptionsCheck
import org.evensteven.phone.service.npu.NpuCaptionsCheck

/**
 * Every build except engine-free and F-Droid (#834) carries the NPU
 * engine, so [LiveCaptionsSupport] may become supported once the
 * hardware check passes. The check itself runs through the binder to
 * the `:npu` process ([DeviceNpuCaptionsCheck.hardwareResult]) - this
 * (main) process loads no native code for it. Callers run it off the
 * main thread.
 */
fun npuEngineBundled(): Boolean = true

fun runNpuHardwareCheck(context: Context): LiveCaptionsSupport.State =
    captionsState(DeviceNpuCaptionsCheck(context).hardwareResult())

internal fun captionsState(result: NpuCaptionsCheck.Result): LiveCaptionsSupport.State =
    when (result) {
        NpuCaptionsCheck.Result.Supported -> LiveCaptionsSupport.State.SUPPORTED
        is NpuCaptionsCheck.Result.Unsupported ->
            // No answer is not a "no", and neither is a first failure: the
            // stored choice must survive a busy phone.
            if (result.reason == NpuCaptionsCheck.Reason.PROBE_TIMEOUT || !result.confirmed) {
                LiveCaptionsSupport.State.UNKNOWN
            } else {
                LiveCaptionsSupport.State.UNSUPPORTED
            }
    }

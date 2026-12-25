package org.evensteven.phone.service

import android.content.Context

/**
 * Builds without `-PnpuCaptions` carry no NPU engine (#834): live
 * captions are known unsupported at once and no hardware probe exists.
 * Twin of the NPU captions build's `NpuHardwareSupport.kt`; exactly
 * one of the two is on a build's source path.
 */
fun npuEngineBundled(): Boolean = false

fun runNpuHardwareCheck(context: Context): LiveCaptionsSupport.State =
    LiveCaptionsSupport.State.UNSUPPORTED

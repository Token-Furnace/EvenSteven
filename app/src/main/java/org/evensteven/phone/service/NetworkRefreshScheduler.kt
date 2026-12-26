package org.evensteven.phone.service

/**
 * Pure JVM (no Android imports) extract of the network refresh scheduling
 * logic from [SipForegroundService.scheduleNetworkRefresh].
 *
 * Functions:
 *   - targetUptimeMs: computes the target uptime millis given a base uptime and delay.
 *   - shouldReplace: decides whether a new scheduled target should replace a pending
 *     one, based on uptime comparison with a Long.MaxValue sentinel mapped to null.
 */
object NetworkRefreshScheduler {

  /** Returns [nowUptimeMs] + [delayMs]. */
  fun targetUptimeMs(nowUptimeMs: Long, delayMs: Long): Long = nowUptimeMs + delayMs

  /**
   * Returns true if a new target should replace a pending target.
   *
   * The [pendingTargetUptimeMs] Long.MaxValue sentinel is mapped to null before
   * comparison:  Long.MAX_VALUE means "no pending refresh".
   *
   * @return true when pending is null OR newTarget < pending
   */
  fun shouldReplace(pendingTargetUptimeMs: Long?, newTargetUptimeMs: Long): Boolean {
    val pending = if (pendingTargetUptimeMs == Long.MAX_VALUE) null else pendingTargetUptimeMs
    return pending == null || newTargetUptimeMs < pending
  }
}
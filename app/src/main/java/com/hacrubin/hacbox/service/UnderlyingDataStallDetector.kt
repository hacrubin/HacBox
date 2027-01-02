package com.hacrubin.hacbox.service

import com.hacrubin.hacbox.data.model.CoreLogEntry
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

internal enum class CorroborationOutcome {
    REACHABLE,
    UNREACHABLE,
    INCONCLUSIVE,
}

internal enum class CoreLogTimeoutClass {
    NONE,
    DIRECT_OR_DNS,
    PROXY,
}

internal data class StallProbeRequest(
    val handle: Long,
    val generation: Long,
    val reason: String,
)

internal data class StallReportAction(
    val handle: Long,
    val generation: Long,
    val hasConnectivity: Boolean,
    val reportCount: Int,
    val reason: String,
)

internal data class StallDetectorSnapshot(
    val activeHandle: Long?,
    val generation: Long,
    val cellularSuspended: Boolean,
    val probeInFlight: Boolean,
    val reportedBad: Boolean,
    val reportsOnOutage: Int,
)

private val CORROBORATION_ALI_V4: InetAddress = InetAddress.getByAddress(byteArrayOf(223.toByte(), 5, 5, 5))
private val CORROBORATION_DNSPOD_V4: InetAddress = InetAddress.getByAddress(byteArrayOf(119, 29, 29, 29))
private val CORROBORATION_CF_V4: InetAddress = InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))
private val CORROBORATION_ALI_V6: InetAddress = InetAddress.getByAddress(
    byteArrayOf(0x24, 0x00, 0x32, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x01),
)
private val CORROBORATION_DNSPOD_V6: InetAddress = InetAddress.getByAddress(
    byteArrayOf(0x24, 0x02, 0x4e, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x00),
)
private val CORROBORATION_CF_V6: InetAddress = InetAddress.getByAddress(
    byteArrayOf(0x26, 0x06, 0x47, 0x00, 0x47, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0x11, 0x11),
)

internal fun selectCorroborationTargets(
    hasIpv4: Boolean,
    hasGlobalIpv6: Boolean,
): List<InetSocketAddress> = when {
    !hasIpv4 && !hasGlobalIpv6 -> emptyList()
    hasGlobalIpv6 && !hasIpv4 -> listOf(
        InetSocketAddress(CORROBORATION_ALI_V6, 443),
        InetSocketAddress(CORROBORATION_DNSPOD_V6, 53),
        InetSocketAddress(CORROBORATION_CF_V6, 443),
    )
    hasGlobalIpv6 && hasIpv4 -> listOf(
        InetSocketAddress(CORROBORATION_ALI_V4, 443),
        InetSocketAddress(CORROBORATION_DNSPOD_V4, 53),
        InetSocketAddress(CORROBORATION_CF_V4, 443),
        InetSocketAddress(CORROBORATION_ALI_V6, 443),
    )
    else -> listOf(
        InetSocketAddress(CORROBORATION_ALI_V4, 443),
        InetSocketAddress(CORROBORATION_DNSPOD_V4, 53),
        InetSocketAddress(CORROBORATION_CF_V4, 443),
    )
}

internal fun classifyCoreLogTimeout(level: Int, message: String): CoreLogTimeoutClass {
    // sing-box levels: 0=PANIC, 1=FATAL, 2=ERROR, 3=WARN, 4=INFO, 5=DEBUG, 6=TRACE
    if (level > 3 || message.isBlank()) return CoreLogTimeoutClass.NONE
    val lower = message.lowercase()
    val isTimeout = lower.contains("i/o timeout") || lower.contains("context deadline exceeded")
    if (!isTimeout) return CoreLogTimeoutClass.NONE
    if (lower.contains("outbound/direct") ||
        lower.contains("process dns packet") ||
        lower.contains("dns-direct") ||
        lower.contains("dns-physical") ||
        lower.contains("android-physical")
    ) {
        return CoreLogTimeoutClass.DIRECT_OR_DNS
    }
    if (lower.contains("outbound/") && !lower.contains("outbound/block")) {
        return CoreLogTimeoutClass.PROXY
    }
    return CoreLogTimeoutClass.NONE
}

internal fun classifyConnectThrowable(t: Throwable): CorroborationOutcome {
    if (t is ConnectException) {
        val msg = t.message?.lowercase().orEmpty()
        // A refusal is a response, so it cannot confirm a silent downlink.
        if (msg.contains("econnrefused") || msg.contains("connection refused")) {
            return CorroborationOutcome.REACHABLE
        }
    }
    // Local policy, permissions and socket errors say nothing about cellular reachability.
    return if (t is SocketTimeoutException) CorroborationOutcome.UNREACHABLE else CorroborationOutcome.INCONCLUSIVE
}

internal fun aggregateCorroborationOutcomes(outcomes: List<CorroborationOutcome>): CorroborationOutcome {
    if (outcomes.any { it == CorroborationOutcome.REACHABLE }) {
        return CorroborationOutcome.REACHABLE
    }
    if (outcomes.isEmpty() || outcomes.any { it == CorroborationOutcome.INCONCLUSIVE }) {
        return CorroborationOutcome.INCONCLUSIVE
    }
    return CorroborationOutcome.UNREACHABLE
}

/** Tracks cellular evidence only. All event times use elapsed realtime except log timestamps. */
internal class UnderlyingDataStallDetector {
    private var activeHandle: Long? = null
    private var generation = 0L
    private var suspended = false
    private var probeInFlight = false
    private var lastProbeFinishedMs = 0L
    private var lastBadReportMs = 0L
    private var reportsOnOutage = 0

    private val directFailures = ArrayDeque<Long>()
    private val proxyFailures = ArrayDeque<Long>()
    private var lastLogWallMs = 0L
    private val seenAtLastTime = mutableMapOf<String, Int>()
    private var lastLogPollMs = 0L
    private var lastLogCount = -1

    private var uplinkStartMs = 0L
    private var lastUplinkMs = 0L
    private var uplinkBytes = 0L
    private var uplinkTicks = 0
    private var lastDownlinkMs = 0L

    @Synchronized
    fun snapshot() = StallDetectorSnapshot(
        activeHandle, generation, suspended, probeInFlight, reportsOnOutage > 0, reportsOnOutage,
    )

    // Null suspension state means the network is not known to be cellular.
    @Synchronized
    fun onActiveNetworkChanged(
        handle: Long?,
        cellularSuspended: Boolean?,
        nowMs: Long,
        wallNowMs: Long,
        reset: Boolean = false,
    ) {
        val cellularHandle = handle.takeIf { cellularSuspended != null }
        val changed = cellularHandle != activeHandle
        if (!changed && !reset && suspended == (cellularSuspended == true)) return
        if (changed) lastBadReportMs = 0L
        activeHandle = cellularHandle
        suspended = cellularSuspended == true
        generation++
        probeInFlight = false
        lastProbeFinishedMs = 0L
        reportsOnOutage = 0
        lastLogWallMs = wallNowMs
        seenAtLastTime.clear()
        lastLogPollMs = 0L
        lastLogCount = -1
        lastDownlinkMs = nowMs
        clearEvidence()
    }

    @Synchronized
    fun isCurrent(request: StallProbeRequest): Boolean =
        probeInFlight && request.handle == activeHandle && request.generation == generation

    @Synchronized
    fun isCurrent(action: StallReportAction): Boolean =
        !suspended && action.handle == activeHandle && action.generation == generation &&
            action.reportCount == reportsOnOutage

    @Synchronized
    fun onTrafficTick(
        nowMs: Long,
        totalUpDelta: Long,
        totalDownDelta: Long,
    ): Pair<StallReportAction?, StallProbeRequest?> {
        if (activeHandle == null || suspended) return null to null
        if (totalDownDelta > 0L) return recovered(nowMs, "downlink-recovered") to null
        if (totalUpDelta > 0L) {
            if (uplinkTicks == 0 || nowMs - lastUplinkMs > MAX_UPLINK_GAP_MS) {
                uplinkStartMs = nowMs
                uplinkBytes = 0L
                uplinkTicks = 0
            }
            lastUplinkMs = nowMs
            uplinkBytes += totalUpDelta
            uplinkTicks++
        }
        return null to requestProbe(nowMs, hasNewUplink = totalUpDelta > 0L)
    }

    @Synchronized
    fun onLogLine(level: Int, message: String, entryWallMs: Long, nowMs: Long): StallProbeRequest? {
        if (activeHandle == null || suspended || entryWallMs < lastLogWallMs) return null
        val kind = classifyCoreLogTimeout(level, message)
        if (kind == CoreLogTimeoutClass.NONE) return null
        advanceLogTime(entryWallMs)
        val key = message.trim()
        seenAtLastTime[key] = (seenAtLastTime[key] ?: 0) + 1
        record(kind, nowMs)
        return requestProbe(nowMs)
    }

    @Synchronized
    fun shouldPollRecentLogs(nowMs: Long, logCount: Int, hasActivity: Boolean): Boolean {
        if (!canProbe(nowMs) || logCount <= 0 || nowMs - lastDownlinkMs < 5_000L) return false
        // A full Go ring replaces old entries without increasing its count.
        val full = logCount >= LOG_RING_CAPACITY
        if (!full && logCount == lastLogCount) return false
        val interval = if (full && !hasActivity) 20_000L else 8_000L
        if (lastLogPollMs > 0L && nowMs - lastLogPollMs < interval) return false
        lastLogPollMs = nowMs
        lastLogCount = logCount
        return true
    }

    @Synchronized
    fun onRecentLogBatch(entries: List<CoreLogEntry>, wallNowMs: Long, nowMs: Long): StallProbeRequest? {
        if (!canProbe(nowMs)) return null
        val occurrences = mutableMapOf<String, Int>()
        var batchTime = 0L
        for (entry in entries) {
            val ts = entry.timestampMs
            if (ts < lastLogWallMs) continue
            // Polling the ring must not give an old failure a fresh timestamp.
            val age = wallNowMs - ts
            if (age !in 0L..FAILURE_WINDOW_MS) continue
            val eventMs = nowMs - age
            if (eventMs <= maxOf(lastDownlinkMs, lastProbeFinishedMs)) continue
            val kind = classifyCoreLogTimeout(entry.level, entry.message)
            if (kind == CoreLogTimeoutClass.NONE) continue
            advanceLogTime(ts)
            if (batchTime != ts) {
                batchTime = ts
                occurrences.clear()
            }
            val key = entry.message.trim()
            val ordinal = (occurrences[key] ?: 0) + 1
            occurrences[key] = ordinal
            if (ordinal <= (seenAtLastTime[key] ?: 0)) continue
            seenAtLastTime[key] = ordinal
            record(kind, eventMs)
        }
        return requestProbe(nowMs)
    }

    @Synchronized
    fun onCorroborationResult(
        request: StallProbeRequest,
        outcome: CorroborationOutcome,
        nowMs: Long,
    ): StallReportAction? {
        if (!isCurrent(request)) return null
        probeInFlight = false
        lastProbeFinishedMs = nowMs
        clearEvidence()
        return when (outcome) {
            CorroborationOutcome.INCONCLUSIVE -> null
            CorroborationOutcome.REACHABLE -> recovered(nowMs, "probe-recovered")
            CorroborationOutcome.UNREACHABLE -> {
                lastBadReportMs = nowMs
                reportsOnOutage++
                StallReportAction(request.handle, generation, false, reportsOnOutage, request.reason)
            }
        }
    }

    private fun recovered(nowMs: Long, reason: String): StallReportAction? {
        val handle = activeHandle ?: return null
        clearEvidence()
        lastDownlinkMs = nowMs
        if (!probeInFlight && reportsOnOutage == 0) return null
        generation++
        if (probeInFlight) {
            probeInFlight = false
            lastProbeFinishedMs = nowMs
        }
        if (reportsOnOutage == 0) return null
        // A single packet ends the outage, but cannot shorten the per-network cooldown.
        reportsOnOutage = 0
        return StallReportAction(handle, generation, true, 0, reason)
    }

    private fun clearEvidence() {
        directFailures.clear()
        proxyFailures.clear()
        uplinkTicks = 0
        uplinkBytes = 0L
    }

    private fun advanceLogTime(timestamp: Long) {
        if (timestamp > lastLogWallMs) {
            lastLogWallMs = timestamp
            seenAtLastTime.clear()
        }
    }

    private fun record(kind: CoreLogTimeoutClass, eventMs: Long) {
        val queue = if (kind == CoreLogTimeoutClass.DIRECT_OR_DNS) directFailures else proxyFailures
        queue.addLast(eventMs)
        if (queue.size > PROXY_FAILURE_THRESHOLD) queue.removeFirst()
    }

    private fun canProbe(nowMs: Long): Boolean =
        activeHandle != null && !suspended && !probeInFlight && reportsOnOutage < MAX_REPORTS_PER_OUTAGE &&
            (lastBadReportMs == 0L || nowMs - lastBadReportMs >= REPORT_COOLDOWN_MS) &&
            (lastProbeFinishedMs == 0L || nowMs - lastProbeFinishedMs >= PROBE_COOLDOWN_MS)

    private fun requestProbe(nowMs: Long, hasNewUplink: Boolean = false): StallProbeRequest? {
        val handle = activeHandle ?: return null
        if (!canProbe(nowMs)) return null
        val cutoff = nowMs - FAILURE_WINDOW_MS
        while (directFailures.isNotEmpty() && directFailures.first() < cutoff) directFailures.removeFirst()
        while (proxyFailures.isNotEmpty() && proxyFailures.first() < cutoff) proxyFailures.removeFirst()
        val reason = when {
            directFailures.size >= 3 -> "direct-timeouts"
            hasNewUplink && uplinkTicks >= 3 && uplinkBytes >= 2_048L &&
                nowMs - uplinkStartMs >= 10_000L -> "uplink-only-stall"
            proxyFailures.size >= PROXY_FAILURE_THRESHOLD && nowMs - lastDownlinkMs >= 6_000L -> "proxy-timeouts-quiet-dl"
            else -> return null
        }
        probeInFlight = true
        generation++
        return StallProbeRequest(handle, generation, reason)
    }

    private companion object {
        const val LOG_RING_CAPACITY = 1_000 // libcore/logger.go: maxBufferedLogs
        const val MAX_REPORTS_PER_OUTAGE = 3
        const val PROXY_FAILURE_THRESHOLD = 4
        const val REPORT_COOLDOWN_MS = 45_000L
        const val PROBE_COOLDOWN_MS = 15_000L
        const val FAILURE_WINDOW_MS = 20_000L
        const val MAX_UPLINK_GAP_MS = 6_000L
    }
}

package com.hacrubin.hacbox.ui.screens

import com.hacrubin.hacbox.data.db.NodeTrafficDailyEntity

internal data class NodeTrafficTotal(
    val profileId: Long,
    val uplinkBytes: Long,
    val downlinkBytes: Long,
)

internal fun rankNodeTraffic(
    rows: List<NodeTrafficDailyEntity>,
    startKey: String,
    endKey: String,
    includeProxy: Boolean,
    minBytes: Long,
): List<NodeTrafficTotal> {
    if (!includeProxy) return emptyList()
    return rows.asSequence()
        .filter { it.dayKey in startKey..endKey }
        .groupBy { it.profileId }
        .map { (id, days) ->
            NodeTrafficTotal(id, days.sumOf { it.uplinkBytes }, days.sumOf { it.downlinkBytes })
        }
        .filter { it.uplinkBytes + it.downlinkBytes >= minBytes.coerceAtLeast(1L) }
        .sortedByDescending { it.uplinkBytes + it.downlinkBytes }
}

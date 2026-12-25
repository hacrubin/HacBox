package com.hacrubin.hacbox.service

import com.hacrubin.hacbox.data.db.AppTrafficDailyEntity
import com.hacrubin.hacbox.data.db.DomainTrafficDailyEntity
import com.hacrubin.hacbox.data.db.NodeTrafficDailyEntity
import kotlinx.serialization.json.*

internal fun agentTrafficDays(period: String): Long = when (period) {
    "day" -> 1
    "week" -> 7
    "month" -> 30
    else -> throw IllegalArgumentException()
}

private class TrafficTotals {
    var up = 0L
    var down = 0L
    var directUp = 0L
    var directDown = 0L
    val bytes get() = up + down + directUp + directDown

    fun add(u: Long, d: Long, du: Long = 0L, dd: Long = 0L) {
        up += u
        down += d
        directUp += du
        directDown += dd
    }

    fun write(row: JsonObjectBuilder) = with(row) {
        put("proxyUp", up)
        put("proxyDown", down)
        put("directUp", directUp)
        put("directDown", directDown)
        put("totalBytes", bytes)
    }
}

internal fun agentTrafficView(
    p: AgentParams,
    apps: List<AppTrafficDailyEntity>,
    domains: List<DomainTrafficDailyEntity>,
    nodes: List<NodeTrafficDailyEntity>,
): JsonObject {
    require(p.limit in 1..50 && p.tab in setOf("summary", "apps", "domains", "nodes"))
    val total = TrafficTotals()
    val rows = mutableMapOf<String, TrafficTotals>()
    fun row(key: String) = rows.getOrPut(key, ::TrafficTotals)
    apps.forEach {
        total.add(it.proxyUp, it.proxyDown, it.directUp, it.directDown)
        if (p.tab == "apps") row(it.packageName).add(it.proxyUp, it.proxyDown, it.directUp, it.directDown)
    }
    domains.forEach { row(it.domain).add(it.proxyUp, it.proxyDown, it.directUp, it.directDown) }
    nodes.forEach { row(it.profileId.toString()).add(it.uplinkBytes, it.downlinkBytes) }
    return buildJsonObject {
        put("period", p.period)
        put("tab", p.tab)
        total.write(this)
        putJsonArray("items") {
            rows.entries.sortedByDescending { it.value.bytes }.take(p.limit).forEach { (key, stats) ->
                addJsonObject {
                    if (p.tab == "nodes") {
                        put("id", key.toLong())
                        put("txBytes", stats.up)
                        put("rxBytes", stats.down)
                        put("totalBytes", stats.bytes)
                    } else {
                        put("name", if (p.tab == "domains") domainLabel(key) else agentLabel(key))
                        stats.write(this)
                    }
                }
            }
        }
    }
}

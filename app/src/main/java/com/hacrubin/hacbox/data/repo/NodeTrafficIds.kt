package com.hacrubin.hacbox.data.repo

// Subscription refresh allocates fresh Room IDs. Keep the original core's
// references valid across successive refreshes until the next session starts.
internal class NodeTrafficIds {
    private val redirects = mutableMapOf<Long, Long>()

    fun resolve(id: Long): Long = redirects[id] ?: id

    fun remap(ids: Map<Long, Long>) {
        if (ids.isEmpty()) return
        redirects.entries.forEach { entry ->
            ids[entry.value]?.let { entry.setValue(it) }
        }
        ids.forEach { (old, new) ->
            if (old > 0L && new > 0L && old != new) redirects[old] = new
        }
    }

    fun beginSession(activeId: Long, compiledIds: Collection<Long>) {
        if (redirects.isEmpty()) return
        // A refresh may have committed while this runtime was being compiled.
        val live = compiledIds.toHashSet()
        live.add(activeId)
        redirects.keys.retainAll(live)
    }
}

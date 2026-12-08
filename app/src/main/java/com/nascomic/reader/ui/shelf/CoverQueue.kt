package com.nascomic.reader.ui.shelf

/** 主线程上的封面队列。视口变化只替换尚未开工的请求。 */
internal class CoverQueue {
    private val pending = LinkedHashSet<Long>()
    private val running = HashSet<Long>()

    val hasPending: Boolean get() = pending.isNotEmpty()

    fun replace(ids: Iterable<Long>) {
        pending.clear()
        for (id in ids) {
            if (id !in running) pending.add(id)
        }
    }

    fun take(): Long? {
        val id = pending.firstOrNull() ?: return null
        pending.remove(id)
        running.add(id)
        return id
    }

    fun finish(id: Long) {
        running.remove(id)
    }
}

package dev.sleeplog.core

data class MergeResult(
    val entries: List<SleepEntry>,
    val added: Int,
    val updated: Int,
    val unchanged: Int,
)

/**
 * Combines two sets of entries without losing anything:
 * - the same id: the more recently edited version wins (ties keep the current one);
 * - a different id but the same date, bed and wake time: treated as the same night;
 * - everything else is added.
 */
fun mergeEntries(current: List<SleepEntry>, incoming: List<SleepEntry>): MergeResult {
    val byId = LinkedHashMap<String, SleepEntry>(current.size + incoming.size)
    val byShape = HashMap<Triple<Long, Int, Int>, String>()
    fun shape(e: SleepEntry) = Triple(e.date.toEpochDay(), e.bed, e.wake)
    for (e in current) {
        byId[e.id] = e
        byShape[shape(e)] = e.id
    }
    var added = 0
    var updated = 0
    var unchanged = 0
    for (e in incoming) {
        val twinId = if (byId.containsKey(e.id)) e.id else byShape[shape(e)]
        val existing = twinId?.let { byId[it] }
        if (existing == null) {
            byId[e.id] = e
            byShape[shape(e)] = e.id
            added++
        } else if (e.updatedAt > existing.updatedAt && !sameContent(e, existing)) {
            byId.remove(existing.id)
            byShape.remove(shape(existing))
            byId[e.id] = e
            byShape[shape(e)] = e.id
            updated++
        } else {
            unchanged++
        }
    }
    return MergeResult(byId.values.sortedWith(ENTRY_ORDER), added, updated, unchanged)
}

private fun sameContent(a: SleepEntry, b: SleepEntry): Boolean =
    a.date == b.date && a.bed == b.bed && a.wake == b.wake &&
        a.rested == b.rested && a.sleepy == b.sleepy && a.note == b.note

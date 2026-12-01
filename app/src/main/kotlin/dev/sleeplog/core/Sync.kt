package dev.sleeplog.core

import java.security.MessageDigest

/** Desired sleep window and when it was last changed. */
data class Goal(val bed: Int, val wake: Int, val updatedAt: Long)

/**
 * Everything that devices share: records, remembered deletions and the sleep goal.
 * [deleted] maps a record id to the moment it was removed.
 */
data class SyncData(
    val entries: List<SleepEntry>,
    val deleted: Map<String, Long> = emptyMap(),
    val goal: Goal? = null,
) {
    /** Equal fingerprints mean equal content, whatever order the data is in. */
    fun fingerprint(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(line: String) {
            digest.update(line.toByteArray(Charsets.UTF_8))
            digest.update(10)
        }
        for (e in entries.sortedBy { it.id }) add(canonical(e))
        for ((id, at) in deleted.toSortedMap()) add("d|${id.length}|$id|$at")
        goal?.let { add("g|${it.bed}|${it.wake}|${it.updatedAt}") }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

private fun canonical(e: SleepEntry): String =
    "e|${e.id.length}|${e.id}|${e.date}|${e.bed}|${e.wake}|${e.rested}|${e.sleepy}|" +
        "${e.updatedAt}|${e.createdAt}|${e.note.length}|${e.note}"

/** True when the user would see no difference between the two records. */
fun sameContent(a: SleepEntry, b: SleepEntry): Boolean =
    a.date == b.date && a.bed == b.bed && a.wake == b.wake &&
        a.rested == b.rested && a.sleepy == b.sleepy && a.note == b.note

private fun shapeOf(e: SleepEntry) = Triple(e.date.toEpochDay(), e.bed, e.wake)

/** The later edit wins; equal times are settled by content so every device agrees. */
private fun winner(a: SleepEntry, b: SleepEntry): SleepEntry = when {
    a.updatedAt != b.updatedAt -> if (a.updatedAt > b.updatedAt) a else b
    canonical(a) >= canonical(b) -> a
    else -> b
}

private fun winner(a: Goal?, b: Goal?): Goal? = when {
    a == null -> b
    b == null -> a
    a.updatedAt != b.updatedAt -> if (a.updatedAt > b.updatedAt) a else b
    a.bed * DAY_MIN + a.wake >= b.bed * DAY_MIN + b.wake -> a
    else -> b
}

/**
 * Two-way merge used for synchronisation. The order of the arguments does not matter and
 * merging the result again changes nothing.
 *
 * - the same record: the later edit wins;
 * - a deletion beats every edit made before it, and loses to edits made after it;
 * - two records with the same date, bed and wake time are one night: one survives.
 */
fun mergeSync(a: SyncData, b: SyncData): SyncData {
    val deleted = HashMap<String, Long>(a.deleted)
    for ((id, at) in b.deleted) deleted[id] = maxOf(at, deleted[id] ?: at)

    val byId = HashMap<String, SleepEntry>(a.entries.size + b.entries.size)
    for (list in listOf(a.entries, b.entries)) {
        for (e in list) {
            val old = byId[e.id]
            byId[e.id] = if (old == null) e else winner(old, e)
        }
    }

    val nights = HashMap<Triple<Long, Int, Int>, SleepEntry>(byId.size)
    for (e in byId.values.sortedBy { it.id }) {
        val removedAt = deleted[e.id]
        if (removedAt != null) {
            if (removedAt >= e.updatedAt) continue
            deleted.remove(e.id)
        }
        val twin = nights[shapeOf(e)]
        if (twin == null) {
            nights[shapeOf(e)] = e
        } else {
            val keep = winner(twin, e)
            val drop = if (keep === twin) e else twin
            nights[shapeOf(e)] = keep
            // Remember exactly this version as removed, so it does not come back.
            deleted[drop.id] = drop.updatedAt
        }
    }
    return SyncData(nights.values.sortedWith(ENTRY_ORDER), deleted, winner(a.goal, b.goal))
}

/**
 * Returns [preferred] with its edit times raised so that, wherever the two sides disagree,
 * a following [mergeSync] with [other] keeps the preferred side. Records that only [other]
 * knows about are still added by the merge: choosing a side never throws additions away.
 */
fun prioritize(preferred: SyncData, other: SyncData): SyncData {
    val rivals = other.entries.associateBy { it.id }
    val rivalNights = other.entries.groupBy { shapeOf(it) }
    val entries = preferred.entries.map { mine ->
        var beat = other.deleted[mine.id] ?: Long.MIN_VALUE
        rivals[mine.id]?.let { if (!sameContent(it, mine)) beat = maxOf(beat, it.updatedAt) }
        rivalNights[shapeOf(mine)]?.forEach { if (it.id != mine.id) beat = maxOf(beat, it.updatedAt) }
        if (beat >= mine.updatedAt) mine.copy(updatedAt = beat + 1) else mine
    }
    val deleted = preferred.deleted.mapValues { (id, at) -> maxOf(at, rivals[id]?.updatedAt ?: at) }
    var goal = preferred.goal
    val theirs = other.goal
    if (goal != null && theirs != null && theirs.updatedAt >= goal.updatedAt &&
        (theirs.bed != goal.bed || theirs.wake != goal.wake)
    ) {
        goal = goal.copy(updatedAt = theirs.updatedAt + 1)
    }
    return SyncData(entries, deleted, goal)
}

/** How one list of records differs from another, as a person would count it. */
data class Changes(val added: Int, val changed: Int, val removed: Int) {
    /** Changes that overwrite or take away something that was there. */
    val destructive: Int get() = changed + removed
    val isEmpty: Boolean get() = added == 0 && changed == 0 && removed == 0
}

fun diff(before: List<SleepEntry>, after: List<SleepEntry>): Changes {
    val next = after.associateBy { it.id }
    val nextNights = after.associateBy { shapeOf(it) }
    val kept = HashSet<String>(before.size)
    var changed = 0
    var removed = 0
    for (old in before) {
        // A record that lives on under another id is a change, not a loss.
        val now = next[old.id] ?: nextNights[shapeOf(old)]
        if (now == null) {
            removed++
        } else {
            kept.add(now.id)
            if (!sameContent(old, now)) changed++
        }
    }
    return Changes(added = after.count { it.id !in kept }, changed = changed, removed = removed)
}

/** Below this many overwritten or removed records a sync never needs to ask. */
const val CONFIRM_MIN = 5

/** More than half of the existing records would be overwritten or removed: ask first. */
fun needsConfirmation(changes: Changes, existing: Int): Boolean =
    changes.destructive >= CONFIRM_MIN && changes.destructive * 2 > existing

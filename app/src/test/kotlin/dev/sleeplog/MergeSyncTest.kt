package dev.sleeplog

import dev.sleeplog.core.Changes
import dev.sleeplog.core.Goal
import dev.sleeplog.core.SleepEntry
import dev.sleeplog.core.SyncData
import dev.sleeplog.core.diff
import dev.sleeplog.core.mergeSync
import dev.sleeplog.core.needsConfirmation
import dev.sleeplog.core.prioritize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class MergeSyncTest {
    private fun data(vararg entries: SleepEntry, deleted: Map<String, Long> = emptyMap(), goal: Goal? = null) =
        SyncData(entries.toList(), deleted, goal)

    private val a = entry(id = "a", updatedAt = 10)
    private val b = entry(TODAY.minusDays(1), id = "b", updatedAt = 10)

    @Test
    fun additionsFromBothSidesSurvive() {
        val merged = mergeSync(data(a), data(b))
        assertEquals(listOf("b", "a"), merged.entries.map { it.id })
    }

    @Test
    fun laterEditWinsWhicheverSideItIsOn() {
        val newer = a.copy(rested = 9, updatedAt = 20)
        assertEquals(9, mergeSync(data(a), data(newer)).entries.single().rested)
        assertEquals(9, mergeSync(data(newer), data(a)).entries.single().rested)
    }

    @Test
    fun deletionBeatsOlderEditsAndLosesToNewerOnes() {
        val removed = data(deleted = mapOf("a" to 15L))
        assertTrue(mergeSync(data(a), removed).entries.isEmpty())
        assertEquals(15L, mergeSync(data(a), removed).deleted["a"])
        val revived = mergeSync(data(a.copy(updatedAt = 16)), removed)
        assertEquals(1, revived.entries.size)
        assertFalse("a" in revived.deleted)
    }

    @Test
    fun theSameNightUnderTwoIdsBecomesOneAndStaysOne() {
        val twin = a.copy(id = "z", rested = 3, updatedAt = 20)
        val merged = mergeSync(data(a), data(twin))
        assertEquals(listOf("z"), merged.entries.map { it.id })
        // The dropped copy must not come back from a device that still has it.
        assertEquals(listOf("z"), mergeSync(merged, data(a)).entries.map { it.id })
        // But a later edit of it that makes it a different night is a real record.
        val moved = a.copy(wake = hm(8), updatedAt = 30)
        assertEquals(2, mergeSync(merged, data(moved)).entries.size)
    }

    @Test
    fun newerGoalWins() {
        val old = data(goal = Goal(hm(23), hm(7), 0))
        val chosen = data(goal = Goal(hm(1), hm(9), 5))
        assertEquals(hm(1), mergeSync(old, chosen).goal!!.bed)
        assertEquals(hm(1), mergeSync(chosen, old).goal!!.bed)
        assertEquals(chosen.goal, mergeSync(SyncData(emptyList()), chosen).goal)
    }

    @Test
    fun preferringASideKeepsItsVersionButNeverDropsAdditions() {
        val phone = data(a.copy(rested = 1, updatedAt = 5), deleted = mapOf("b" to 3L), goal = Goal(hm(22), hm(6), 1))
        val extra = entry(TODAY.minusDays(2), id = "c", updatedAt = 4)
        val cloud = data(a.copy(rested = 9, updatedAt = 50), b, extra, goal = Goal(hm(1), hm(9), 40))

        val phoneWins = mergeSync(prioritize(phone, cloud), cloud)
        assertEquals(listOf("c", "a"), phoneWins.entries.map { it.id })
        assertEquals(1, phoneWins.entries.last().rested)
        assertEquals(hm(22), phoneWins.goal!!.bed)

        val cloudWins = mergeSync(phone, prioritize(cloud, phone))
        assertEquals(listOf("c", "b", "a"), cloudWins.entries.map { it.id })
        assertEquals(9, cloudWins.entries.last().rested)
        assertEquals(hm(1), cloudWins.goal!!.bed)
    }

    @Test
    fun preferringASideAlsoSettlesTwinNights() {
        val mine = data(a.copy(id = "m", rested = 1, updatedAt = 1))
        val theirs = data(a.copy(id = "t", rested = 9, updatedAt = 99))
        assertEquals("m", mergeSync(prioritize(mine, theirs), theirs).entries.single().id)
        assertEquals("t", mergeSync(mine, prioritize(theirs, mine)).entries.single().id)
    }

    @Test
    fun differencesAreCountedAsAPersonWould() {
        val before = listOf(a, b)
        val after = listOf(a.copy(rested = 4), entry(TODAY.minusDays(5), id = "n"))
        assertEquals(Changes(added = 1, changed = 1, removed = 1), diff(before, after))
        // A twin that survives under another id is not a loss.
        assertEquals(Changes(0, 0, 0), diff(listOf(a), listOf(a.copy(id = "other"))))
    }

    @Test
    fun confirmationOnlyForLargeDestructiveChanges() {
        assertFalse(needsConfirmation(Changes(added = 1000, changed = 0, removed = 0), 0))
        assertFalse(needsConfirmation(Changes(0, 0, removed = 4), 4))
        assertTrue(needsConfirmation(Changes(0, 0, removed = 5), 5))
        assertFalse(needsConfirmation(Changes(0, changed = 5, removed = 0), 100))
        assertTrue(needsConfirmation(Changes(0, changed = 30, removed = 30), 100))
    }

    /** Random histories on several devices: merging is order independent and converges. */
    @Test
    fun randomHistoriesAlwaysConverge() {
        repeat(300) { seed ->
            val random = Random(seed)
            fun device(): SyncData {
                val entries = LinkedHashMap<String, SleepEntry>()
                val deleted = HashMap<String, Long>()
                repeat(random.nextInt(0, 12)) {
                    val id = "id${random.nextInt(8)}"
                    if (random.nextInt(4) == 0) {
                        entries.remove(id)
                        deleted[id] = random.nextLong(1, 20)
                    } else {
                        deleted.remove(id)
                        entries[id] = entry(
                            TODAY.minusDays(random.nextLong(3)),
                            bed = hm(22 + random.nextInt(2)),
                            wake = hm(7),
                            rested = random.nextInt(3),
                            id = id,
                            updatedAt = random.nextLong(1, 20),
                        )
                    }
                }
                return SyncData(entries.values.toList(), deleted, Goal(hm(23), hm(7 + random.nextInt(2)), random.nextLong(4)))
            }
            val x = device()
            val y = device()
            val z = device()
            val xy = mergeSync(x, y)
            assertEquals("commutative, seed $seed", xy.fingerprint(), mergeSync(y, x).fingerprint())
            assertEquals("idempotent, seed $seed", xy.fingerprint(), mergeSync(xy, xy).fingerprint())
            assertEquals("absorbing, seed $seed", xy.fingerprint(), mergeSync(xy, y).fingerprint())
            assertEquals("absorbing, seed $seed", xy.fingerprint(), mergeSync(x, xy).fingerprint())

            // Devices that take turns through one cloud copy end up identical.
            var cloud = SyncData(emptyList())
            val devices = mutableListOf(x, y, z)
            repeat(3) {
                for (i in devices.indices) {
                    cloud = mergeSync(devices[i], cloud)
                    devices[i] = cloud
                }
            }
            val prints = devices.map { it.fingerprint() }.toSet()
            assertEquals("converged, seed $seed", 1, prints.size)
            // No two records describe the same night, and nothing alive is also deleted.
            val shapes = cloud.entries.map { Triple(it.date, it.bed, it.wake) }
            assertEquals(shapes.size, shapes.toSet().size)
            assertTrue(cloud.entries.none { it.id in cloud.deleted })
        }
    }
}

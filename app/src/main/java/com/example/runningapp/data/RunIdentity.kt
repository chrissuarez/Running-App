package com.example.runningapp.data

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

/**
 * The permanent id a Run is known by outside the app — the Gym app and the hub (#562).
 *
 * The auto-increment [RunnerSession.id] stays the app's own key; [RunnerSession.runId] is the one
 * that never changes, through an edit, an update or a restore.
 *
 * A Run recorded from now on gets a random id ([newRunId]). A Run kept before ids existed is named
 * once, by the upgrade, from its start time ([backfill]): a name-based UUID (v5) in a fixed
 * namespace, so the same history upgraded twice — on this phone, or from a pre-upgrade Archive
 * restored later — comes out with the same ids, and the hub never sees one Run as two.
 */
object RunIdentity {

    /** Fixed forever: changing it would give every pre-upgrade Run a new identity. */
    private val NAMESPACE: UUID = UUID.fromString("6f1c2a7e-3b9d-4c55-8e21-9a0d4b7c5e13")

    fun newRunId(): String = UUID.randomUUID().toString()

    /**
     * Ids for Runs that have none, keyed by internal id, from `(id, startTime)` pairs.
     *
     * Named `run:<startTime>`. Two Runs that started in the same millisecond would collide, so
     * the second and later (in internal-id order, which a restore keeps) get `run:<startTime>#n`.
     */
    fun backfill(rows: List<Pair<Long, Long>>): Map<Long, String> {
        val ids = LinkedHashMap<Long, String>()
        rows.sortedWith(compareBy({ it.second }, { it.first }))
            .groupBy { it.second }
            .forEach { (startTime, sameStart) ->
                sameStart.forEachIndexed { n, (id, _) ->
                    val name = if (n == 0) "run:$startTime" else "run:$startTime#$n"
                    ids[id] = nameBasedUuid(name)
                }
            }
        return ids
    }

    /** RFC 4122 version 5: SHA-1 of namespace + name. */
    internal fun nameBasedUuid(name: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
        sha1.update(ByteBuffer.allocate(16)
            .putLong(NAMESPACE.mostSignificantBits)
            .putLong(NAMESPACE.leastSignificantBits)
            .array())
        val hash = sha1.digest(name.toByteArray(Charsets.UTF_8))
        hash[6] = ((hash[6].toInt() and 0x0f) or 0x50).toByte()
        hash[8] = ((hash[8].toInt() and 0x3f) or 0x80).toByte()
        val buffer = ByteBuffer.wrap(hash, 0, 16)
        return UUID(buffer.long, buffer.long).toString()
    }
}

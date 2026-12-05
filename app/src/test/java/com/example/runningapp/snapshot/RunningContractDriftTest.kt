package com.example.runningapp.snapshot

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import stronger.runningcontract.RunningSnapshotContract
import stronger.runningcontract.SnapshotCheck
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The copy of the Running snapshot contract under `app/src/test/resources/stronger/runningcontract/`
 * against its master in chrissuarez/stronger (branch `spec/gym-app-v1`) (#563).
 *
 * Two halves, because the master repo is private and the raw GitHub URL its README suggests needs a
 * token no build here carries:
 * - Always: every copied file hashes to the copied `SHA256SUMS`, which is the master's own file, so
 *   an edit to the copy is caught offline.
 * - When a checkout of chrissuarez/stronger is named in the `STRONGER_REPO` environment variable:
 *   the copied `SHA256SUMS` equals the master's on `origin/spec/gym-app-v1`, read with `git show`
 *   (fetch first to see the latest). Skipped, not failed, when no checkout is named.
 */
class RunningContractDriftTest {

    @Test
    fun `every copied contract file matches the copied checksums`() {
        assertEquals(RunningSnapshotContract.readChecksums(), RunningSnapshotContract.computeChecksums())
    }

    @Test
    fun `the copied examples read as the contract says they do`() {
        listOf("normal", "empty-history", "run-without-effort-score").forEach {
            assertEquals(it, SnapshotCheck.Valid(1), RunningSnapshotContract.check(RunningSnapshotContract.example(it)))
        }
        assertEquals(SnapshotCheck.Newer(2), RunningSnapshotContract.check(RunningSnapshotContract.example("newer-version")))
    }

    @Test
    fun `the copied checksums match the master copy`() {
        val repo = System.getenv("STRONGER_REPO")?.takeIf { it.isNotBlank() }?.let(::File)
        assumeTrue("STRONGER_REPO not set; master comparison skipped", repo != null && repo.isDirectory)
        val process = ProcessBuilder(
            "git", "-C", repo!!.path, "show",
            "origin/spec/gym-app-v1:running-contract/src/main/resources/stronger/runningcontract/SHA256SUMS",
        ).redirectErrorStream(false).start()
        val master = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { "git show failed in $repo" }
        val copy = javaClass.getResourceAsStream("/stronger/runningcontract/SHA256SUMS")!!
            .bufferedReader().readText()
        assertEquals("the contract copy has drifted from the master; copy the new files in", master, copy)
    }
}

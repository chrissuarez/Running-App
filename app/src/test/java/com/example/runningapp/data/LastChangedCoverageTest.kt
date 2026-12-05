package com.example.runningapp.data

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every `UPDATE sessions` that writes a column the archive carries also advances `lastChanged`
 * (#562). Reads the DAO source, because a hand-listed set of statements is the thing that went
 * stale three times in review.
 */
class LastChangedCoverageTest {

    private val archived = listOf(
        "zone1Seconds", "effortScore", "weatherTempC", "movingTimeSeconds", "perceivedEffort",
        "sessionNote", "distanceKm", "bandedOnMaxHr", "isWalk", "endTime",
    )

    @Test
    fun `every statement that changes archived content moves lastChanged`() {
        val source = listOf("src/main/java", "app/src/main/java")
            .map { File(it, "com/example/runningapp/data/AppDatabase.kt") }
            .first { it.exists() }.readText()
            // Migrations sit after the DAOs and run before the column exists / stamp every row once.
            .substringBefore("const val SET_RUN_ID_SQL")
        val statements = Regex("UPDATE sessions\\s+SET(.*?)(?:WHERE|\"\"\"|\"\\)|\"\\s*\\))", RegexOption.DOT_MATCHES_ALL)
            .findAll(source).map { it.groupValues[1] }.toList()
        assertTrue(statements.size > 5)
        val missing = statements.filter { sql ->
            archived.any { Regex("\\b$it\\s*=").containsMatchIn(sql) } &&
                !sql.contains("lastChanged") && !sql.contains("ADVANCE_LAST_CHANGED")
        }
        assertTrue("statements missing lastChanged: $missing", missing.isEmpty())
    }
}

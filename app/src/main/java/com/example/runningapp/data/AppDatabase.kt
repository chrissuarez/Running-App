package com.example.runningapp.data

import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.example.runningapp.HrZone
import com.example.runningapp.HrProfile
import com.example.runningapp.analysis.Medal
import com.example.runningapp.analysis.RecordType
import com.example.runningapp.hrZoneOf
import com.example.runningapp.routes.RouteAsKept
import com.example.runningapp.routes.RouteClimbBanked
import com.example.runningapp.routes.RouteMerged
import com.example.runningapp.routes.RouteRedrawn
import com.example.runningapp.routes.libraryRedrawn
import com.example.runningapp.run.RunMode
import com.example.runningapp.run.RunRoute
import com.example.runningapp.training.HistoryBestEffort
import com.example.runningapp.training.STAGE_EVIDENCE_MIN_SECONDS
import kotlinx.coroutines.flow.Flow

/**
 * The one statement that takes away the row of a Run that never recorded a second (#314).
 *
 * Named here rather than written inline so the test that proves what it does can run the very
 * statement the phone runs ([SessionDao.deleteSessionIfItRecordedNothing]).
 */
const val DELETE_RUN_THAT_RECORDED_NOTHING = """
    DELETE FROM sessions
    WHERE id = :sessionId
      AND endTime = 0
      AND NOT EXISTS (SELECT 1 FROM hr_samples WHERE sessionId = :sessionId)
      AND NOT EXISTS (SELECT 1 FROM track_points WHERE sessionId = :sessionId)
"""

/**
 * The `SET` fragment every write to an outward-facing Run field carries (#562): the Run's
 * `lastChanged` moves to now, and strictly past its old value even when two writes land inside one
 * second, so a changed Run never keeps the stamp of the content it had before.
 *
 * The rule, stated once: any `UPDATE sessions` that writes a column the archive carries (settled
 * totals, feel, note, distance, Walk mark, weather, moving time, zone seconds, Effort Score, bands)
 * includes this. Bookkeeping flags (`stageSettled`, `recordsScored`, `segmentsTimed`,
 * `ranAlongRouteId`) are not archived and do not.
 */
const val ADVANCE_LAST_CHANGED =
    "lastChanged = MAX(lastChanged + 1, CAST(strftime('%s','now') AS INTEGER) * 1000)"

/** The Walk mark's statement: stamped with the caller's clock, but never at or behind the old stamp. */
const val SET_IS_WALK =
    "UPDATE sessions SET isWalk = :isWalk, lastChanged = MAX(lastChanged + 1, :changedAt) WHERE id = :sessionId"

/**
 * The one statement that settles a Run's row, and the whole of the rule that only one settler may
 * (#315, #382).
 *
 * **The Run's row is settled by the write that finds it unsettled.** A Run's row is created at START
 * with `endTime = 0` and must be finished exactly once, by one of two writers that finish it
 * differently: the Run's own finalize, with the totals it banked second by second as it ran, and the
 * rescue, with totals rebuilt from what reached the database
 * ([SessionRepository.rescueRunLostToTeardown]). `endTime = 0` in the `WHERE` is that rule, asked of
 * the row itself at the instant of the write: the first settler to arrive writes, and every settler
 * after it changes nothing and is told so by a zero.
 *
 * **Why the rule lives here and not in an in-memory claim.** It was a claim first — a per-Run
 * compare-and-set both settlers had to win before writing — and a claim is an approximation of a
 * database fact. Approximations lose Runs. The teardown took the claim before it knew whether it
 * could rescue anything, and for a Run with no reconstructable seconds (a short strapless treadmill
 * Run) the rescue then wrote nothing at all — while the Run's own finalize, having found the claim
 * gone, had already stood down. Nobody settled the row and it stayed at `endTime = 0`: gone from
 * history, the export and the coach. Handing the claim back on that failure was considered and
 * declined: the rescue discovers it cannot rebuild deep inside an asynchronous settling, long after
 * the finalize has asked for the claim and stood down, so a hand-back moves the window rather than
 * closing it. Only the row can say whether the row is settled.
 *
 * **One statement rather than a read and then a write**, for the reason
 * [DELETE_RUN_THAT_RECORDED_NOTHING] is one statement: the two settlers do not observe each other —
 * one runs from the session thread's dispatch of a STOP, the other from `onDestroy` on main — so a
 * check taken before a write is a decision about a row that can change in between, and both would
 * pass it. SQLite evaluates the condition and the update as one statement, so there is no such
 * in-between and no ordering of arrivals that writes the row twice.
 *
 * **Only the settling columns**, listed one by one rather than writing the row back whole. Everything
 * here is a fact about the Run's *finish* that a settler derives; everything absent is somebody
 * else's, and most of it is the runner's own — the Walk mark, the effort, the note, a stated
 * distance, all written from the feel sheet while the finalize is still waiting out the recorder's
 * tail writes (#317). A whole-row `@Update` from a copy read before that wait silently undid them.
 * Naming the columns means a settler cannot overwrite what it did not measure, whenever its copy of
 * the row was read.
 *
 * `stageSettled` and `walkBreaksCount` are in the list because one settler each derives them — the
 * rescue marks a rebuilt Run as owing the Plan nothing ([finishedFromRecord]), the finalize banks
 * the Run's walk breaks — and both settlers pass through one statement so that the rule is written
 * down once. The other passes its own row's value, which is what it already had.
 *
 * Named here rather than written inline so the test that proves what it does can run the very
 * statement the phone runs ([SessionDao.settleRunRowIfUnsettled]).
 */
const val SETTLE_RUN_ROW_IF_UNSETTLED = """
    UPDATE sessions SET
        endTime = :endTime,
        durationSeconds = :durationSeconds,
        avgBpm = :avgBpm,
        maxBpm = :maxBpm,
        distanceKm = :distanceKm,
        avgPaceMinPerKm = :avgPaceMinPerKm,
        noDataSeconds = :noDataSeconds,
        zone1Seconds = :zone1Seconds,
        zone2Seconds = :zone2Seconds,
        zone3Seconds = :zone3Seconds,
        zone4Seconds = :zone4Seconds,
        zone5Seconds = :zone5Seconds,
        effortScore = :effortScore,
        walkBreaksCount = :walkBreaksCount,
        isRunWalkMode = :isRunWalkMode,
        startLatitude = :startLatitude,
        startLongitude = :startLongitude,
        stageSettled = :stageSettled,
        $ADVANCE_LAST_CHANGED
    WHERE id = :sessionId AND endTime = 0
"""

/**
 * The statement behind [SessionDao.rememberRunAlongRoute] (#420) — a constant of its own so it can
 * be run against a real engine (`RememberRunAlongRouteQueryTest`).
 *
 * Named here because the `WHERE` is the whole rule and not a filter: `ranAlongRouteId IS NULL` is
 * how "nothing ever moves this column" is made true of the write rather than promised in front of
 * it. Every other shape — read it, decide, then write — leaves a gap two savers can both walk into.
 */
const val REMEMBER_RUN_ALONG_ROUTE =
    "UPDATE sessions SET ranAlongRouteId = :routeId " +
        "WHERE id = :sessionId AND ranAlongRouteId IS NULL"

/**
 * The reads a Simulation Run must stay out of (#560), named here rather than written inline so
 * `SimulationRunQueryTest` can put the very statements the DAO runs to a real engine — the same
 * reason as [RUNS_OWING_A_STAGE_SETTLEMENT] below. See each [SessionDao] query for what it feeds.
 */
const val SCORED_RUNS_SQL = """
    SELECT startTime, effortScore, isWalk, ranAtUtcOffsetSeconds FROM sessions
    WHERE endTime > 0 AND effortScore IS NOT NULL AND isSimulationRun = 0
    ORDER BY startTime ASC
"""

/** The read behind [SessionDao.getRunVolumesFlow] — see [SCORED_RUNS_SQL]. */
const val RUN_VOLUMES_SQL = """
    SELECT startTime, distanceKm, durationSeconds, movingTimeSeconds, effortScore,
           ranAtUtcOffsetSeconds FROM sessions
    WHERE endTime > 0 AND isSimulationRun = 0
    ORDER BY startTime ASC
"""

/** The read behind [SessionDao.snapshotRuns] — see [SCORED_RUNS_SQL]. */
const val SNAPSHOT_RUNS_SQL = """
    SELECT runId, startTime, endTime, effortScore, isWalk, ranAtUtcOffsetSeconds,
           durationSeconds FROM sessions
    WHERE endTime > 0 AND isSimulationRun = 0
    ORDER BY startTime ASC
"""

/** The read behind [SessionDao.getSessionIdsMissingRecordScoring] — see [SCORED_RUNS_SQL]. */
const val RUNS_OWING_RECORD_SCORING_SQL =
    "SELECT id FROM sessions WHERE recordsScored = 0 AND endTime > 0 AND isSimulationRun = 0 " +
        "ORDER BY startTime ASC"

/** The read behind [SessionDao.anyRecordScoringOwedFlow] — see [SCORED_RUNS_SQL]. */
const val ANY_RECORD_SCORING_OWED_SQL =
    "SELECT EXISTS(SELECT 1 FROM sessions " +
        "WHERE recordsScored = 0 AND endTime > 0 AND isSimulationRun = 0)"

/** The read behind [SessionDao.getSessionIdsMissingSegmentTiming] — see [SCORED_RUNS_SQL]. */
const val RUNS_OWING_SEGMENT_TIMING_SQL =
    "SELECT id FROM sessions WHERE segmentsTimed = 0 AND endTime > 0 AND isSimulationRun = 0 " +
        "ORDER BY startTime ASC"

/** The read behind [SessionDao.anySegmentTimingOwedFlow] — see [SCORED_RUNS_SQL]. */
const val ANY_SEGMENT_TIMING_OWED_SQL =
    "SELECT EXISTS(SELECT 1 FROM sessions " +
        "WHERE segmentsTimed = 0 AND endTime > 0 AND isSimulationRun = 0)"

/** The read behind [SessionDao.getAiEligibleIdsIn] — see [SCORED_RUNS_SQL]. */
const val AI_ELIGIBLE_IDS_IN_SQL =
    "SELECT id FROM sessions " +
        "WHERE id IN (:sessionIds) AND includeInAiTraining = 1 AND isSimulationRun = 0"

/**
 * The Runs the launch pass owes a Stage settlement — see [SessionDao.getSessionIdsOwingStageSettlement].
 *
 * Named here rather than written inline so the test that proves what the mark does can run the very
 * question the phone asks, alongside the two statements that write it
 * ([SETTLE_RUN_ROW_IF_UNSETTLED], [HAND_THE_STAGE_QUESTION_BACK]). A hand-copied `WHERE` in a test
 * is free to drift from the one the pass runs, and then the mark is proved against a question
 * nobody asks (#383).
 */
const val RUNS_OWING_A_STAGE_SETTLEMENT =
    "SELECT id FROM sessions WHERE stageSettled = 0 AND endTime > 0 AND isSimulationRun = 0 " +
        "ORDER BY startTime ASC"

/**
 * Reopen a Run's Stage question, for the one settler that can know the mark on it was never a
 * judgement (#383).
 *
 * The rescue writes `stageSettled = 1` on every Run it puts back, and it is right to: a Run
 * rebuilt from its record reached no finish and no finish sheet, and a graduation granted off one a
 * launch later would be the app judging a Run nobody closed — the pass over history the graduation
 * rule refuses to make (ADR 0016, [finishedFromRecord]).
 *
 * One Run breaks that premise, and only since the row became the settlers' mutual exclusion
 * ([SETTLE_RUN_ROW_IF_UNSETTLED]): a Run its runner **did** close, whose own finalize lost the race
 * for the row. The rescue cannot tell it from any other — it sees the row and the record, and
 * neither says a runner ever closed the Run — so the mark goes on, the launch pass looks for
 * `stageSettled = 0` and never sees it, and the Run gets no Stage credit and no coach evaluation,
 * ever. The Run's own finalize is the only settler that knows better, and it knows only once it has
 * been told it lost.
 *
 * So this is that finalize's answer, and it is deliberately the smallest one: it reopens the
 * question and leaves every total the winner wrote exactly where it is. Nothing is judged from here
 * — the graduation rule stated in a second place is a rule free to drift from the first, and the
 * winner's after-run measurements are still running behind this call. The launch pass pays the debt
 * ([SessionRepository.settleStagesMissedAtTheFinish]), which is what a rescued Run its runner closed
 * should always have got.
 *
 * **Unconditional beyond the id, because nothing can have judged this Run.** Every settlement there
 * is refuses a Run already carrying the mark ([SessionRepository.settleUnderSettling]), and every
 * one of them needs a finished row before it will judge at all. The rescue wrote `endTime` and
 * `stageSettled` in the one statement ([SETTLE_RUN_ROW_IF_UNSETTLED]), so there is no instant in
 * which a row reads as finished and unjudged: not for the launch pass, which asks for exactly that
 * pair ([RUNS_OWING_A_STAGE_SETTLEMENT]), and not for the finish sheet, whose wait for the finalize
 * is satisfied by that same write and which then reads the mark under its own lock and stands down.
 * A sheet answered *after* this write finds the question open and judges it carrying the runner's
 * word, which is the better of the two settlements and the one it should always have been.
 *
 * **Not carried into the rescue instead**, which is the other shape this could have taken: teach
 * the teardown the fact and stamp `stageSettled` from it, the way [RunLostToTeardown
 * .AwaitingItsRow.runnerStopped] already does for a Run with no row. It cannot be. That Run's stop
 * is visible because a Run with no id *holds* its finalize in a buffer the teardown reads; a Run
 * with a row performs its effects the moment they are produced, so at the instant the teardown
 * takes its snapshot there is nothing to see — the STOP publishes the Run's state before it walks
 * its effects, and a snapshot from that beat says RUNNING and no more. The fact exists only on the
 * finalize's side, and only after it has lost.
 *
 * **What is knowingly left** is a process reclaimed between the rescue's write and the losing
 * finalize reaching this statement. The mark then stands and the Run's Stage is lost, which is the
 * ticket's own harm surviving in the one window where nothing in a dying process could close it.
 * It is an instant rather than the seconds the unfixed case ran to, and nothing durable can be
 * written earlier: until the finalize is told it lost, it has nothing to say.
 */
const val HAND_THE_STAGE_QUESTION_BACK = """
    UPDATE sessions SET stageSettled = 0 WHERE id = :sessionId
"""

/**
 * Settle a Run's row from a settler's finished copy of it, if no other settler has already (#382).
 *
 * The one door both settlers go through — the Run's own finalize
 * ([com.example.runningapp.HrForegroundService.finalizeRun]) and the rescue
 * ([SessionRepository.rescueRunLostToTeardown]) — so that "which columns settling writes" is stated
 * once and cannot drift into two lists that disagree. Each settler still builds the whole finished
 * [RunnerSession] it believes in; this takes the settling columns off it and leaves the rest of the
 * row alone.
 *
 * A caller answered `false` measured a Run that is already finished. It must not go on to do the
 * work that hangs off a Run being finished — the journal line, the after-run measurements, the
 * Plan's settlement — because the settler that won the row is doing them, or has.
 *
 * @return whether this call was the write that settled the row.
 */
suspend fun SessionDao.settleRunRow(finished: RunnerSession): Boolean =
    settleRunRowIfUnsettled(
        sessionId = finished.id,
        endTime = finished.endTime,
        durationSeconds = finished.durationSeconds,
        avgBpm = finished.avgBpm,
        maxBpm = finished.maxBpm,
        distanceKm = finished.distanceKm,
        avgPaceMinPerKm = finished.avgPaceMinPerKm,
        noDataSeconds = finished.noDataSeconds,
        zone1Seconds = finished.zone1Seconds,
        zone2Seconds = finished.zone2Seconds,
        zone3Seconds = finished.zone3Seconds,
        zone4Seconds = finished.zone4Seconds,
        zone5Seconds = finished.zone5Seconds,
        effortScore = finished.effortScore,
        walkBreaksCount = finished.walkBreaksCount,
        isRunWalkMode = finished.isRunWalkMode,
        startLatitude = finished.startLatitude,
        startLongitude = finished.startLongitude,
        stageSettled = finished.stageSettled,
    ) == 1

@Entity(tableName = "sessions", indices = [Index(value = ["runId"], unique = true)])
data class RunnerSession(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startTime: Long,
    val endTime: Long = 0,
    val durationSeconds: Long = 0,
    val avgBpm: Int = 0,
    val maxBpm: Int = 0,
    // The target this run actually had, so in-target time survives a later change to the global
    // (#97). Written from the global today; the workout becomes its source in #107.
    val targetZone: Int = HrZone.DEFAULT_TARGET.number,
    val zone1Seconds: Long = 0,
    val zone2Seconds: Long = 0,
    val zone3Seconds: Long = 0,
    val zone4Seconds: Long = 0,
    val zone5Seconds: Long = 0,
    val runMode: String = "treadmill",
    val distanceKm: Double = 0.0,
    val avgPaceMinPerKm: Double = 0.0,
    val noDataSeconds: Long = 0L,
    val walkBreaksCount: Int = 0,
    val isRunWalkMode: Boolean = false,
    val includeInAiTraining: Boolean = true,
    // Post-run "How did that feel?" feedback. Context only — must never feed
    // the Effort/TRIMP or Fitness/Fatigue/Form math (#60).
    val perceivedEffort: Int? = null,
    val sessionNote: String? = null,
    // Start position, captured from the first GPS fix of the run. Null for treadmill/no-GPS
    // sessions, or if no fix arrived before the run ended.
    val startLatitude: Double? = null,
    val startLongitude: Double? = null,
    // Weather snapshot at save (#79), fetched from Open-Meteo off the save path.
    val weatherTempC: Double? = null,
    val weatherFeelsLikeC: Double? = null,
    val weatherHumidityPercent: Int? = null,
    val weatherWindSpeedKmh: Double? = null,
    val weatherConditionCode: Int? = null,
    // The run minus the spells the runner spent going nowhere, computed from the recorded track
    // the way Strava computes it (#163). Null until it has been computed: a run recorded before
    // v19, a run still being written, or a run with no GPS track to compute it from.
    val movingTimeSeconds: Long? = null,
    /**
     * What the Run cost the runner: Edwards zone-weighted TRIMP over its own seconds (#61), banked
     * at the finish because it is a fact about the Run rather than a view of it.
     *
     * Null is "no score", and it is not the same as a zero. A Run that recorded no heart rate at all
     * — no Strap, or one that never read — has nothing to score and shows nothing; a Run that spent
     * every second below Zone 1 scores 0, which is a measurement of a very easy hour. Also null on
     * every Run recorded before v21, until the history backfill (#62) reaches them.
     *
     * Deliberately unrelated to [perceivedEffort]: that is how the Run *felt*, and it must never
     * feed this or anything derived from it.
     */
    val effortScore: Int? = null,
    /**
     * Whether this Run has been measured against the record book (#210).
     *
     * False is a debt, not a verdict: it says nobody has scored this Run yet, never that the Run
     * won nothing. A Run scores itself the moment it finishes, but that scoring can be missed —
     * the process killed between the row being stamped finished and the book being written, or
     * the write itself throwing and being logged — and nothing revisits a finished Run afterwards.
     * The launch pass ([SessionRepository.scoreMissedRecords]) finds every finished Run still
     * carrying a false here and scores it.
     *
     * Written only once scoring has *returned*, never in the same breath as the row being stamped
     * finished. That way any ending in between leaves the Run owing a scoring, which costs one
     * redundant re-score at the next launch — and re-scoring is safe, because a Run's own standing
     * rows are dropped before it is ranked again.
     *
     * Not a replacement for the whole-history seeded mark, which answers a different question: this
     * says "this Run was measured", that covers a hole *below* the stored top three, which only a
     * full rebuild can fill.
     */
    val recordsScored: Boolean = false,
    /**
     * Whether this Run has been put to the runner's Segments (#70).
     *
     * False is a debt, exactly as [recordsScored]'s false is: it says nobody has walked this Run
     * against the Segments yet, never that it crossed none of them. A Run is put to them the moment
     * it finishes, and that can be missed the same way a scoring can — the process reclaimed after
     * the row is stamped finished, or the walk itself throwing. The launch pass
     * ([SessionRepository.payWhatSegmentTimingOwes]) finds every finished Run still carrying a false
     * here and walks it.
     *
     * Written only once the walk has *returned*, for [recordsScored]'s reason: an ending in between
     * costs one redundant re-walk at the next launch, which is safe because a walk replaces a pair's
     * efforts rather than adding to them.
     *
     * **Every Run recorded before v35 arrives already timed**, which is not a claim that any of them
     * has been. It is the other half of a pair of debts: a Segment carries one of its own
     * ([Segment.historyTimed]), and every Segment that exists — including every one cut before this
     * shipped — walks the whole of history itself. History is therefore covered from the Segment's
     * side, and a column defaulting to a debt would have every Run in the runner's life walk every
     * Segment a second time on the first launch after the upgrade.
     */
    val segmentsTimed: Boolean = false,
    /**
     * The Max HR this Run's zone seconds are banded against, and beside it [bandedOnRestingHr] —
     * the Reserve the numbers on this row mean something against (#228). Written with the row at
     * START from [com.example.runningapp.run.RunConfig.hrProfile], the Reserve the Run is recorded
     * under, so anything re-reading its beats afterwards asks the Run rather than guessing at one
     * from settings that have since moved on.
     *
     * Named for what it is rather than for where it came from, because one thing does move it: a
     * re-tally re-bands every finished Run onto another Reserve and stamps this as it goes
     * ([SessionRepository.recomputeZoneSecondsAndEffortForAllRuns]). A row left naming the Reserve
     * it was *recorded* under would then be describing seconds it no longer holds.
     *
     * The two numbers are one fact and must be read as a pair — see [bandedOnHrProfile], which is
     * the only way anything should ask.
     *
     * Null means "whatever history is banded against" ([com.example.runningapp.historyHrProfile]):
     * a Run recorded before v24 that no re-tally has reached since. There is no backfill, because
     * the pair those rows would be filled with is exactly what that fallback reads.
     */
    val bandedOnMaxHr: Int? = null,
    /** The resting heart rate half of the Reserve this Run is banded on — see [bandedOnMaxHr]. */
    val bandedOnRestingHr: Int? = null,
    /**
     * The Stage this Run was recorded under (#234), written with the row at START from
     * [com.example.runningapp.run.RunConfig.ranUnderStageId] — the Stage in force when the runner
     * pressed it.
     *
     * It is here because a Stage is graduated on evidence, and evidence has to belong to the Stage
     * it is offered to. Without it the coach was shown the last three Runs full stop, so the moment
     * a Stage was graduated the next evaluation still read the Runs before it — most of them the
     * work of the Stage just left. Harmless for a Stage asking for consistency; not harmless for
     * one asking for a time, where one Stage's Run could graduate the next one too, and a
     * graduation cannot be taken back.
     *
     * Unlike [bandedOnMaxHr] nothing ever moves this: it is where a Run happened, and no later
     * re-reading of the Run changes that.
     *
     * Null is "no Stage recorded", not "no Stage": a Run recorded before v25, or one run with no
     * plan attached. Such a Run can never answer a Stage's requirement — see
     * [SessionDao.getLast3AiEligibleRunsOfStage] — which errs towards graduating late rather than
     * twice. There is no backfill, because the only Stage a backfill could write is whichever one
     * the runner is on now, which is exactly the guess this exists to stop.
     */
    val ranUnderStageId: String? = null,
    /**
     * The Stage's Workout this Run followed (#292), written with the row at START from
     * [com.example.runningapp.run.RunConfig.workout] — the Workout the card was showing when the
     * runner pressed it, and never the shape the coach prescribed into it (a Prescription changes a
     * Workout's numbers and never its identity, #113).
     *
     * It is here for one question: when the runner last ran their Stage's Test. That date is
     * derived and not claimed (ADR 0001) — a stored "last tested" field would be a second copy of a
     * fact history already holds, and it would drift the first time a Run was deleted — so history
     * has to be able to say which Runs were the Test, and nothing in a stored Run said so. Its
     * shape does not: a Test is a Workout the plan *named* as one ([com.example.runningapp.WorkoutTemplate.isTest]).
     *
     * Like [ranUnderStageId] nothing ever moves it, and null is "no Workout recorded": a Run
     * recorded before v30, one that skipped today's plan, and one run with no plan attached are all
     * the same null. There is no backfill — the only Workout a backfill could write is a guess, and
     * a wrongly-guessed Test would silence the prompt for three weeks.
     */
    val ranUnderWorkoutId: String? = null,
    /**
     * Whether the runner walked this one (#275) — a Run marked as a Walk, and nothing more
     * elaborate than that. There is no activity taxonomy here and no per-second classification: one
     * whole-Run flag, defaulting to a Run.
     *
     * **Never inferred, and never written by the app on its own.** A treadmill Run has no GPS and no
     * measured pace, so there is nothing in a stored Run that distinguishes a walk from a run;
     * guessing would rewrite curves nobody asked to change. It is set by the runner on the "How did
     * that feel?" sheet at the finish and changed on the Run's own page for ever afterwards, which
     * is also why every Run recorded before v29 — and every Run in an older archive — comes back a
     * Run. There is no backfill and there will not be one.
     *
     * **It does not touch the Effort Score.** The Score measures what the heart did, and a Zone-2
     * walk really did cost the heart what a Zone-2 easy run costs it. What it changes is what the
     * curves read: the whole Score builds Fitness, and only
     * [com.example.runningapp.training.WALK_FATIGUE_SHARE] of it is carried into Fatigue, because the
     * fatigue that degrades a runner's form is largely mechanical and walking barely pays it.
     *
     * **A Walk contests no record** ([com.example.runningapp.analysis.bestEffortsOf]), completes no
     * prescribed workout and graduates no Stage. It still counts towards Goals, still fills the
     * weekly volume bars, and still appears in history and in the coach's prompt, where it is named
     * as a Walk.
     *
     * Marking one is the one edit to a finished Run that can take a medal off it, so it goes through
     * the record book's mend ([SessionRepository.markAsWalk]).
     */
    val isWalk: Boolean = false,
    /**
     * Whether Simulation was on when this Run started (#560) — a **Simulation Run**.
     *
     * Fixed at START and never moved: Simulate toggled mid-Run does not change what the Run set out
     * as. A Simulation Run keeps its place in History and its own page, and counts toward nothing —
     * every query that feeds a count reads `isSimulationRun = 0` — and it is never AI-eligible.
     * Rows from before v46 read false: nothing on them says they were simulated, and none is guessed.
     */
    val isSimulationRun: Boolean = false,
    /**
     * Whether this Run's Stage has been settled — the app's graduation rule asked of it, and the
     * coach asked after (#297). See [SessionRepository.settleStageForRun].
     *
     * False is a debt, exactly as [recordsScored]'s false is: it says the question has not been put
     * yet, never that the answer was no. What makes it a debt rather than a step in the finish is
     * [isWalk]: the mark is the runner's own word, given on the finish sheet *after* STOP, and a
     * Walk graduates nothing — so a Stage settled at STOP is settled before the one fact that can
     * withdraw the Run from the judgement. The settlement therefore waits for the sheet to resolve,
     * and this column is what carries the wait across a process that dies in between, for the
     * launch pass ([SessionRepository.settleStagesMissedAtTheFinish]) to pay.
     *
     * Written only once the settlement has *returned*, never beside the row being stamped finished,
     * for [recordsScored]'s reason: an ending in between leaves the debt standing rather than
     * losing the Run its graduation for good.
     *
     * **Every Run recorded before v31 arrives already settled**, which is the migration doing
     * nothing rather than a fact about those Runs. The rule is forwards-only (ADR 0016): a pass that
     * jumped the runner two Stages on old evidence is the highest-stakes version of the one act the
     * app can never undo, and a column defaulting to a debt would have made the first launch after
     * the upgrade exactly that pass.
     */
    val stageSettled: Boolean = false,
    /**
     * How far east of UTC the runner was when they pressed START, in seconds (#304) — written with
     * the row at START from the phone's own zone, and the whole of what says which calendar day
     * this Run happened on.
     *
     * It is here because a day is not a property of a moment. Every reader used to take [startTime]
     * and re-read it in whatever zone the phone happened to be in at the time of asking, so a Run
     * at half past eleven at night moved to a different calendar day the moment the runner flew:
     * the weekly bars re-totalled, the curve's day moved, the GPX came out named for the wrong
     * evening. Most of that self-corrects on the way home, which is what made it easy to live with —
     * but a Plan Completion records its day once and can never re-earn it
     * ([com.example.runningapp.training.PlanCompletion]), so for that one fact the wrong day is
     * permanent.
     *
     * Seconds rather than hours because zones offset by three quarters of an hour exist. An offset
     * rather than a zone id because the offset is the fact: a zone id would have to be resolved back
     * through that year's daylight-saving rules to say anything, and governments rewrite those after
     * the fact. It follows that this says where the runner's clock was and not where the runner was
     * — two countries on the same offset are the same thing here, which is all a day boundary asks.
     *
     * Like [ranUnderStageId] nothing ever moves it: it is where a Run happened, and no later reading
     * of the Run changes that.
     *
     * Null is "this Run never wrote one down": every Run recorded before v32, and every Run in an
     * older archive. Those are read the way they always were, in the zone the phone is in now — see
     * [com.example.runningapp.ranOn], which is the only way anything should ask. There is no
     * backfill, because the only offset a backfill could write is the one the phone is on today,
     * which is exactly the guess this exists to stop.
     */
    val ranAtUtcOffsetSeconds: Int? = null,
    /**
     * The Route this Run set out to follow (#56), written with the row at START from
     * [com.example.runningapp.run.RunConfig.route] — the course picked on the screen the runner
     * pressed START on, and null for a Run following none.
     *
     * An id and not a copy of the line. A Route is a plan the runner keeps in a library they edit
     * between Runs (ADR 0014), and this Run recorded its own Track of where it actually went; the
     * course it set out on is a third thing, and the only honest way to say it is to name the row.
     * There is deliberately no foreign key, for the reason [Route] itself gives: the library must be
     * emptiable without a single Run being disturbed. So a Route deleted afterwards leaves this
     * naming a row that is gone, which reads as "the course this Run followed is no longer kept" —
     * a true statement, and the one every reader here already handles by drawing nothing.
     *
     * Like [ranUnderStageId] nothing ever moves it: it is what the Run set out to do, and no later
     * reading of the Run changes that. Null is also every Run recorded before v39, and there is no
     * backfill — a Run that went over a course's ground is not a Run that was following it, and
     * guessing which is which is exactly what writing it down at START exists to stop.
     */
    val ranAlongRouteId: Long? = null,
    /**
     * Which way round the Run set out along [ranAlongRouteId] — true for the course run against the
     * order its line is kept in.
     *
     * **Against the line as kept, not against the way the runner has made usual** (#466). The line
     * is written once and never rewritten ([Route.polyline]), so this answer stays true for ever; a
     * course flipped after this Run moves [Route.flipped] and nothing here. The pre-run switch is
     * relative to the usual way, and is turned into this at START
     * ([com.example.runningapp.ui.runRouteSetOutAlong]).
     *
     * Only meaningful beside an id, and false for every Run following no course. False rather than
     * null because there is no third state to tell apart: a Run either set out the way the line is
     * kept or the other way, and a Run following nothing has done neither, which "not reversed"
     * says as truthfully as a null would. Read the pair through [ranAlongRoute], which is the only
     * way anything should ask.
     */
    val ranAlongRouteReversed: Boolean = false,
    /**
     * The Run's permanent id outside the app (#562) — see [RunIdentity]. Random for a new Run; named
     * from the start time, once, for a Run kept before ids existed ([MIGRATION_45_46]). Never
     * rewritten: not by an edit, an update or a restore.
     */
    @ColumnInfo(defaultValue = "")
    val runId: String = RunIdentity.newRunId(),
    /**
     * When something the Gym app or the hub is sent about this Run last changed, epoch millis UTC
     * (#562). Moved by every write that changes such a field ([SessionDao.setIsWalk] is the one the
     * runner reaches today); the upgrade sets it to the upgrade's own time so every Run is sent once.
     */
    @ColumnInfo(defaultValue = "0")
    val lastChanged: Long = System.currentTimeMillis(),
)

/**
 * What is left of a deleted Run (#562): its permanent id, when it was deleted, and its last contents.
 *
 * A delete still takes the Run's row and everything recorded under it out of history, which is what
 * keeps a deleted Run out of every screen and out of Fitness, Fatigue and Form with no read having
 * to remember to skip it. The tombstone is written in the same transaction
 * ([SessionDao.tombstoneAndDelete]), so the hub can learn of the delete and keep what was deleted,
 * and nothing that reads `sessions` ever sees it.
 */
@Entity(tableName = "run_tombstones")
data class RunTombstone(
    @PrimaryKey val runId: String,
    /** The internal id the Run had in this database. */
    val sessionId: Long,
    val startTime: Long,
    val endTime: Long,
    /** The delete's time, epoch millis UTC: a tombstone's last-changed time. */
    val lastChanged: Long,
    /** The deleted row as JSON, so the hub can keep the Run's last contents. */
    val lastContents: String,
)

/**
 * The course this Run set out to follow and which way round, or null for a Run following none (#56).
 *
 * The one door for the question, so no reader has to remember that the direction means nothing
 * without an id beside it.
 */
fun RunnerSession.ranAlongRoute(): RunRoute? {
    val routeId = ranAlongRouteId ?: return null
    return RunRoute(routeId, ranAlongRouteReversed)
}

/**
 * The Reserve this Run's zone seconds are banded against, or null for a Run that has none of its
 * own (#228) — for which the caller's fallback is what history is banded against
 * ([com.example.runningapp.historyHrProfile]).
 *
 * The one door for the question, because the two stored numbers are one fact: a row half-filled
 * would otherwise be read as a Max HR against somebody else's resting heart rate, which is a
 * Reserve no Run was ever recorded under. Only a pair that is wholly there is the Run's own.
 */
fun RunnerSession.bandedOnHrProfile(): HrProfile? {
    val maxHr = bandedOnMaxHr ?: return null
    val restingHr = bandedOnRestingHr ?: return null
    return HrProfile(maxHr, restingHr)
}

/**
 * Whether the run has been saved with its totals. A row is inserted when the run starts and
 * stamped with an end time only when it finishes, so a zero here means the run is still being
 * written to — the state anything reading a run as a whole (the GPX export, #84) must wait for.
 */
fun RunnerSession.isFinished(): Boolean = endTime > 0

/**
 * Whether the Run was recorded on a treadmill — the one thing that distinguishes two Runs now that
 * the four session types are gone (#94), and the sole thing separating a Stated Distance from a
 * measured one (#231, ADR 0008).
 *
 * Asked here rather than by comparing `runMode` against a string wherever it comes up: an unknown
 * value has to fall the same way everywhere, and [RunMode.ofSettingValue] is where that is decided.
 */
fun RunnerSession.isTreadmill(): Boolean = RunMode.ofSettingValue(runMode) == RunMode.TREADMILL

/**
 * Whether this is a treadmill Run that has not been told how far it went (#543, #544).
 *
 * A treadmill has no track to measure, so its distance is the one number only the runner can
 * supply. Anything written out of the Run as soon as its page opens — the summary, the file posted
 * to Garmin — waits on this, or it goes out without the distance the runner types a moment later.
 */
fun RunnerSession.awaitsStatedDistance(): Boolean = isTreadmill() && distanceKm <= 0.0

/** The five zone columns, reachable by zone rather than by name. */
fun RunnerSession.secondsInZone(zone: HrZone): Long = when (zone) {
    HrZone.ENDURANCE -> zone1Seconds
    HrZone.MODERATE -> zone2Seconds
    HrZone.TEMPO -> zone3Seconds
    HrZone.THRESHOLD -> zone4Seconds
    HrZone.ANAEROBIC -> zone5Seconds
}

/**
 * Time on target: exactly the target zone's own seconds.
 *
 * Derived rather than stored. The old `timeInTargetZoneSeconds` column banked by *band* while
 * the five zone columns banked by *zone*, so it could only ever disagree with the numbers beside
 * it (#106). Now that a target is a zone, "in target" means "in zone N" and there is nothing
 * left to store.
 */
val RunnerSession.inTargetZoneSeconds: Long
    get() = secondsInZone(HrZone.ofNumberOrDefault(targetZone))

@Entity(
    tableName = "hr_samples",
    foreignKeys = [
        ForeignKey(
            entity = RunnerSession::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("sessionId")]
)
data class HrSample(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val elapsedSeconds: Long,
    val rawBpm: Int,
    val smoothedBpm: Int,
    val connectionState: String,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val paceMinPerKm: Double? = null,
    // Wall clock of the second this sample was banked. [elapsedSeconds] counts *running* seconds, so
    // it stops during a pause and no longer says when the reading happened — which is what anything
    // lining heart rate up against the GPS track needs (#84). Null on rows written before v16.
    val timestampMillis: Long? = null
)

@Entity(
    tableName = "run_walk_interval_stats",
    foreignKeys = [
        ForeignKey(
            entity = RunnerSession::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("sessionId")]
)
data class RunWalkIntervalStat(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val intervalIndex: Int,
    val plannedDurationSeconds: Int,
    val actualRunningDurationBeforeHrTriggerSeconds: Int,
    val timeIntoIntervalWhenHrExceededCapSeconds: Int? = null,
    val hrTriggerEvents: Int,
    val totalTimeSpentWalkingDuringRunIntervalSeconds: Int,
    val avgHrAtTriggerInInterval: Double? = null,
    val avgRecoverySecondsAfterTriggerInInterval: Double? = null
)

/**
 * One Pause of one Run: when the Run's clock stopped, and when it started again (#328).
 *
 * A Pause is the one thing about a Run that the recording could not hold. GPS is torn down for the
 * length of one, so the only mark it left was a bit on the fix that resumed the Run
 * ([TrackPoint.startsAfterPause]) — and a Run with no GPS has no such fix. A treadmill Run's Pauses
 * were written down nowhere, so an Export could state how long they had been in total and never
 * where any of them fell.
 *
 * Both instants are wall clock, and they are the Run's own boundaries rather than the fixes nearest
 * to them: they are taken where the rulebook stopped and restarted the clock. The row is written as
 * the Pause ends, because that is the moment its far side is known.
 *
 * This is a second record of something the track also carries for an outdoor Run, which
 * [ADR 0018](docs/adr/0018-a-pause-is-written-down.md) is where the cost of it is argued. Nothing that
 * reads the *shape* of a Run reads these rows: a Break is still read off the track (ADR 0010), and
 * these say only where the Run's clock stopped.
 */
@Entity(
    tableName = "run_pauses",
    foreignKeys = [
        ForeignKey(
            entity = RunnerSession::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("sessionId")]
)
data class RunPause(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    /** When the Run's clock stopped. */
    val startTimeMillis: Long,
    /** When it started again — a resume, or the Run's own finish for a Run stopped while paused. */
    val endTimeMillis: Long,
)

/**
 * A Run reduced to what a Stage's training record reads of it: the day it fell on (#289), and the
 * seconds it spent in each heart-rate zone (#528).
 *
 * Which Runs are in this set is the query's business — see
 * [SessionDao.getAiEvidenceRunDaysOfStage] — so nothing about *qualifying* is decided here.
 */
data class StageEvidenceDayProjection(
    /**
     * Which Run this is, so the caller can put the Run that has just finished back the way the
     * runner left it — see `SessionRepository.getAiTrainingContext`. The row this read returns can
     * be the pre-sheet one, and the sheet is where a Walk is marked.
     */
    val id: Long,
    val startTime: Long,
    /** The Run's own stamp — see [RunnerSession.ranAtUtcOffsetSeconds] and [com.example.runningapp.ranOn]. */
    val ranAtUtcOffsetSeconds: Int? = null,
    /** The Run's stored seconds in each zone — see [RunnerSession.zone1Seconds]. */
    val zone1Seconds: Long = 0,
    val zone2Seconds: Long = 0,
    val zone3Seconds: Long = 0,
    val zone4Seconds: Long = 0,
    val zone5Seconds: Long = 0,
)

data class MaxSessionLoad30dProjection(
    val maxDistanceKm: Double?,
    val maxDurationSeconds: Long?
)

/**
 * One Run of a Test, reduced to what deciding "was that a test?" needs (#292): when it began, how
 * long it lasted, and which Test it followed.
 *
 * The duration and distance come back with the row rather than being filtered in SQL, because both
 * are judged against the Test's own numbers and those live in the plan — see
 * [SessionDao.getCompletedRunsOfWorkouts].
 */
data class TestRunProjection(
    val startTime: Long,
    val durationSeconds: Int,
    val distanceKm: Double,
    val ranUnderWorkoutId: String,
    /** The Run's own stamp — see [RunnerSession.ranAtUtcOffsetSeconds] and [com.example.runningapp.ranOn]. */
    val ranAtUtcOffsetSeconds: Int? = null,
)

/** One finished Run as the Running snapshot reads it — see [SessionDao.snapshotRuns] (#563). */
data class SnapshotRunProjection(
    val runId: String,
    val startTime: Long,
    val endTime: Long,
    val effortScore: Int?,
    val isWalk: Boolean = false,
    val ranAtUtcOffsetSeconds: Int? = null,
    val durationSeconds: Long,
)

/**
 * A finished Run reduced to the two things the Fitness and Fatigue curves need (#63): the day it
 * began, and what it cost.
 *
 * A projection rather than the whole row because the curves are read over a runner's entire history
 * at once — hundreds of rows of route, weather and zone times, to add up one integer per day.
 */
data class ScoredRunProjection(
    val startTime: Long,
    val effortScore: Int,
    /**
     * Which of the two curves reads how much of the Score — see [RunnerSession.isWalk] (#275).
     *
     * Defaulted to a Run, which is what the column defaults to and what every Run in history is
     * until the runner says otherwise; Room fills it from the query either way.
     */
    val isWalk: Boolean = false,
    /** The Run's own stamp — see [RunnerSession.ranAtUtcOffsetSeconds] and [com.example.runningapp.ranOn]. */
    val ranAtUtcOffsetSeconds: Int? = null,
)

/**
 * A finished Run reduced to what a week of training is totalled from (#64): the day it began, and
 * the three things a week can be counted in.
 *
 * [movingTimeSeconds] comes back beside [durationSeconds] rather than instead of it because a Run
 * recorded before #163, or on a treadmill, has no moving time at all — the caller picks, the same
 * way [paceClockSeconds] does.
 */
data class RunVolumeProjection(
    val startTime: Long,
    val distanceKm: Double,
    val durationSeconds: Long,
    val movingTimeSeconds: Long?,
    val effortScore: Int?,
    /** The Run's own stamp — see [RunnerSession.ranAtUtcOffsetSeconds] and [com.example.runningapp.ranOn]. */
    val ranAtUtcOffsetSeconds: Int? = null,
)

/**
 * One remembered Run on a Route, as that Route's own page prints it (#420).
 *
 * [movingTimeSeconds] comes back beside [durationSeconds] rather than instead of it, the bargain
 * [RunVolumeProjection] makes: a Run recorded before #163 has no moving time at all, so the reader
 * picks ([com.example.runningapp.ui.routeRunsUi]).
 *
 * The Run's own offset travels with the row because a date is the runner's date
 * ([com.example.runningapp.ranOn], #304).
 */
data class RouteRunRow(
    val sessionId: Long,
    val startTime: Long,
    val ranAtUtcOffsetSeconds: Int?,
    val durationSeconds: Long,
    val movingTimeSeconds: Long?,
    val distanceKm: Double,
    /**
     * The runner's own word about this outing — see [RunnerSession.isWalk] (#275).
     *
     * Carried rather than filtered out of the query, because **a Walk contests no record** and a
     * course's best time is a record over one piece of ground, exactly as a Segment's PR is
     * ([com.example.runningapp.segments.mayHoldSegmentEfforts]). It still belongs on the page: a Run
     * that vanished from its own course's list with no explanation reads as lost data, so the row is
     * printed and told why it takes no part ([com.example.runningapp.ui.routeRunsUi]).
     *
     * Defaulted to a Run, which is what the column defaults to and what every Run recorded before
     * v29 comes back as; Room fills it from the query either way.
     */
    val isWalk: Boolean = false,
)

/**
 * The last time one course was run — see [SessionDao.lastRunOnRoutes] (#421).
 *
 * A time and an id, nothing else: what it settles is which of a family's lengths a page opens on,
 * and every other thing about that Run is read by the page once it has landed there.
 */
data class RouteLastRunRow(val routeId: Long, val lastRunStartTime: Long)

/**
 * One finished Run, reduced to what a suggested distance is worked out from — see
 * [SessionDao.recentMeasuredRuns] (#422).
 *
 * The question is "how far does this runner cover in an hour on a day of this kind", so the row
 * carries the ground covered, the clock it was covered against, and the two ids the Run's kind is
 * recovered from ([com.example.runningapp.TrainingPlanProvider.runTypeOfRecordedRun]).
 *
 * [sessionId] answers none of that, and is here for the one reader that must be able to say *which*
 * Run a row is: [SessionRepository.recentMeasuredRunsOnceTheRecordIsComplete], which drops the
 * just-finished Run from the list when it gives up waiting for that Run's record to be completed. It
 * is a column on this row rather than a second query asked beside this one, because a Run this
 * projection admits and a second query's would not is a Run the caller cannot recognise — the guards
 * that decide which Runs count live in [SessionDao.recentMeasuredRuns]'s own `WHERE` and nowhere
 * else, and a second query is a second copy of them to keep in step.
 *
 * The clock is [durationSeconds] and deliberately not `movingTimeSeconds`. What the suggestion
 * multiplies is a *planned* duration — warm-up, walks, cool-down and all
 * ([com.example.runningapp.plannedSeconds]) — so the pace it must be multiplied by is the pace
 * measured over the same kind of clock. Moving time takes the standing-about out of the divisor,
 * which would report a faster pace than the plan's hour will actually produce and send the runner
 * out on a route longer than the session they planned.
 */
data class RunPaceRow(
    val sessionId: Long,
    val ranUnderStageId: String?,
    val ranUnderWorkoutId: String?,
    val durationSeconds: Long,
    val distanceKm: Double,
)

/** How many medals one Run holds — what the medal badge on its History row counts (#51). */
data class SessionMedalCount(
    val sessionId: Long,
    val medals: Int
)

object TrackPointSource {
    const val GPS = "GPS"
    const val BACKFILL = "BACKFILL"
}

@Entity(
    tableName = "track_points",
    foreignKeys = [
        ForeignKey(
            entity = RunnerSession::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("sessionId")]
)
data class TrackPoint(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val latitude: Double,
    val longitude: Double,
    val altitudeMeters: Double? = null,
    // Null for BACKFILL points — historical hr_samples breadcrumbs never recorded GPS accuracy.
    val horizontalAccuracyMeters: Float? = null,
    val verticalAccuracyMeters: Float? = null,
    val speedMps: Float? = null,
    // Raw barometer pressure at the time of the fix, hPa. Null on phones without a barometer.
    val barometerPressureHpa: Float? = null,
    val timestampMillis: Long,
    val source: String,
    // True on the first fix recorded after the run resumed — the far side of a pause, and the only
    // record that one happened at all. Nothing else marks it: a manual pause stops GPS and an
    // auto-pause is not written to the track, so a pause leaves only an absence, and a short one
    // leaves an absence too small to tell from a sparse patch of a run in progress. Anything drawing
    // or measuring the route must break here rather than joining across ground the runner covered
    // while stopped (#84). False on every row recorded before the column existed.
    val startsAfterPause: Boolean = false
)

/**
 * A medal one Run won, and the effort it won it with (#49).
 *
 * The one thing about records that is banked rather than worked out on read. Everything else the
 * detail page shows is measured off the stored track each time it is opened, but a medal is a fact
 * about a Run *relative to every other Run*, and answering "was this a personal best" by re-measuring
 * the whole history would be an hour of GPS arithmetic to draw one card.
 *
 * At most three rows per [type] — the all-time top three — so the table is the record book itself.
 * [value] is seconds or metres, whichever [RecordType.unit] says; there is no row without a
 * [RecordType] to read it by. Deleted with its Run, like every other recording of one.
 */
@Entity(
    tableName = "achievements",
    foreignKeys = [
        ForeignKey(
            entity = RunnerSession::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("sessionId"), Index("type")]
)
data class Achievement(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val type: RecordType,
    val medal: Medal,
    val value: Double
)

@Dao
interface AchievementDao {
    @Insert
    suspend fun insertAchievements(achievements: List<Achievement>)

    /** The whole record book — seven records, three places each, so it is read in one go. */
    @Query("SELECT * FROM achievements")
    suspend fun getAllAchievements(): List<Achievement>

    /** What one Run won, for its own page. */
    @Query("SELECT * FROM achievements WHERE sessionId = :sessionId")
    fun getAchievementsForSessionFlow(sessionId: Long): Flow<List<Achievement>>

    /**
     * The best Run in history at one record, and when it was run — what the Stage card names when
     * the runner has already beaten its bar (#293). Null where nothing has ever placed there.
     *
     * Asked of the record book rather than of the Runs, which is the whole of why it is safe to ask
     * over all of history: the book holds efforts as [com.example.runningapp.analysis.bestEffortsOf]
     * measured or was told them, so a Walk is already absent, a Run still going is already absent,
     * and a treadmill claim is already in. Re-deriving any of that here would be a second reader of
     * a shared measurement, keeping its own rules until the day they drift.
     *
     * The quickest and not the gold, though on an intact book they are the same row: the caller
     * only ever asks this of a record run over a set distance
     * ([com.example.runningapp.BestEffortRequirement], which refuses any other), where the smaller
     * number is the better one. Ordering says so outright rather than leaning on the book holding
     * exactly one gold per record, which is an invariant of how the book is written rather than
     * anything the schema enforces.
     */
    @Query(
        """
        SELECT s.startTime AS runStartedAtMillis, a.value AS seconds,
               s.ranAtUtcOffsetSeconds AS ranAtUtcOffsetSeconds
        FROM achievements a
        JOIN sessions s ON s.id = a.sessionId
        WHERE a.type = :type
        ORDER BY a.value ASC
        LIMIT 1
        """
    )
    fun getQuickestInHistoryFlow(type: RecordType): Flow<HistoryBestEffort?>

    /**
     * How many medals each Run holds, counted in the database rather than by reading the book out
     * and tallying it here (#51).
     *
     * The whole history in one row per Run that won anything, because the History list asks about
     * twenty Runs at once and a query per row is twenty round trips to draw one screen. A Run with
     * no medals is simply absent, which is the same answer as a zero.
     */
    @Query("SELECT sessionId, COUNT(*) AS medals FROM achievements GROUP BY sessionId")
    fun getMedalCountsFlow(): Flow<List<SessionMedalCount>>

    /**
     * What Runs about to be deleted hold, asked once (#50).
     *
     * Read *before* the delete, because the rows cascade away with their Run: what is wanted is
     * which records are about to lose a place, and after the delete there is nothing left to say.
     */
    @Query("SELECT * FROM achievements WHERE sessionId IN (:sessionIds)")
    suspend fun getAchievementsForSessions(sessionIds: List<Long>): List<Achievement>

    /**
     * Clears the records a Run is about to be ranked into, so the rewritten places replace the old
     * ones rather than joining them. Only the types being re-ranked: the rest of the book is
     * untouched by a Run that never contested it.
     */
    @Query("DELETE FROM achievements WHERE type IN (:types)")
    suspend fun deleteAchievementsOfTypes(types: List<RecordType>)
}

@Dao
interface SessionDao {
    @Insert
    suspend fun insertSession(session: RunnerSession): Long

    @Update
    suspend fun updateSession(session: RunnerSession)

    /**
     * Settles a Run's row with the totals one settler measured, if the row is still unsettled — and
     * says whether it was (#315, #382).
     *
     * The rule and every reason for its shape are on [SETTLE_RUN_ROW_IF_UNSETTLED]. Called through
     * [settleRunRow], which is where the parameters are read off the settler's own finished copy of
     * the Run, so that neither settler writes out its own spelling of this list.
     *
     * @return the number of rows settled: 1 if this settler was the one that found the row
     * unfinished, 0 if another had already finished it — or if the row is gone.
     */
    @Query(SETTLE_RUN_ROW_IF_UNSETTLED)
    suspend fun settleRunRowIfUnsettled(
        sessionId: Long,
        endTime: Long,
        durationSeconds: Long,
        avgBpm: Int,
        maxBpm: Int,
        distanceKm: Double,
        avgPaceMinPerKm: Double,
        noDataSeconds: Long,
        zone1Seconds: Long,
        zone2Seconds: Long,
        zone3Seconds: Long,
        zone4Seconds: Long,
        zone5Seconds: Long,
        effortScore: Int?,
        walkBreaksCount: Int,
        isRunWalkMode: Boolean,
        startLatitude: Double?,
        startLongitude: Double?,
        stageSettled: Boolean,
    ): Int

    @Query("SELECT * FROM sessions ORDER BY startTime DESC LIMIT 20")
    fun getLast20Sessions(): Flow<List<RunnerSession>>

    @Query("SELECT * FROM sessions WHERE id = :sessionId")
    suspend fun getSessionById(sessionId: Long): RunnerSession?

    /** A Run by its permanent id, exactly as stored. */
    @Query("SELECT * FROM sessions WHERE runId = :runId LIMIT 1")
    suspend fun getSessionByRunId(runId: String): RunnerSession?

    /**
     * Runs left unfinished by a previous process, oldest first (#192).
     *
     * `endTime = 0` is what every other query here reads as "still being recorded", so the cut-off
     * is what tells a Run that died from the one being recorded right now: [startedBeforeMillis] is
     * the moment this process started, and a Run that began before that cannot be this process's.
     * Passing it in rather than reading the clock here keeps the boundary the caller's, and keeps
     * this query a question about the database rather than about the time.
     */
    @Query("SELECT id FROM sessions WHERE endTime = 0 AND startTime < :startedBeforeMillis ORDER BY startTime ASC")
    suspend fun getInterruptedSessionIds(startedBeforeMillis: Long): List<Long>

    /**
     * Every run there is, oldest first — the whole history, for the archive that has to carry all
     * of it (#85). Unfiltered on purpose: a run still being recorded is part of what the database
     * holds, and an archive that quietly left rows out would not be the backup it claims to be.
     */
    @Query("SELECT * FROM sessions ORDER BY startTime ASC")
    suspend fun getAllSessions(): List<RunnerSession>

    /**
     * How much history is here, and how recent it is — the two numbers a restore weighs the picked
     * file against before replacing any of it (#86).
     *
     * Counted the same unfiltered way as [getAllSessions], and for the same reason: the runner is
     * being told what they stand to lose, and a run still being recorded is part of that.
     */
    @Query("SELECT COUNT(*) FROM sessions")
    suspend fun countSessions(): Int

    /** When the most recent run started, or null when there is no history at all. */
    @Query("SELECT MAX(startTime) FROM sessions")
    suspend fun newestSessionStartTime(): Long?

    /**
     * Every finished Run remembered on one course, newest first — a Route's own history (#420).
     *
     * The first reader of `ranAlongRouteId` (#56), and a reader of nothing else: a Run is on this
     * course because the app wrote it down, never because its shape looks like the line. Watched,
     * because the list moves under an open page — a Run finishing, a Run deleted, a run just saved
     * as this very course.
     *
     * `endTime > 0` for the reason every other query here reads it that way: a Run still being
     * recorded is stamped with its course at START, and its totals are all noughts until it settles.
     * Listed then, it would be a 0:00 that took the best time off the runner.
     *
     * A Walk is listed and not filtered, because it is still a Run on this ground the runner went
     * for — what it may not do is hold the best time, which is decided where the page is built
     * ([RouteRunRow.isWalk], [com.example.runningapp.ui.routeRunsUi]).
     */
    @Query(
        "SELECT id AS sessionId, startTime, ranAtUtcOffsetSeconds, durationSeconds, " +
            "movingTimeSeconds, distanceKm, isWalk FROM sessions " +
            "WHERE ranAlongRouteId = :routeId AND endTime > 0 AND isSimulationRun = 0 " +
            "ORDER BY startTime DESC"
    )
    fun getRunsAlongRouteFlow(routeId: Long): Flow<List<RouteRunRow>>

    /**
     * When each of these courses was last run, for the courses that have been run at all (#421).
     *
     * What a family's page opens on. A course the runner was on last week is the one they mean by
     * the family name, so the page lands there rather than on whichever sibling happens to be
     * shortest or was imported first.
     *
     * `endTime > 0` for [getRunsAlongRouteFlow]'s reason — a Run still being recorded is stamped
     * with its course at START, and landing on it would be answering "which did you last run" with
     * one that is not run yet.
     *
     * **A Walk counts here, and that is not the [RouteRunRow.isWalk] rule being broken.** That rule
     * is about records: a Walk holds no best time. This is not a record — it is the question "which
     * of these lengths were you last out on", and a runner who walked the 8 km yesterday was out on
     * the 8 km yesterday.
     *
     * Read once when a page opens rather than watched: it settles which sibling to show first, and a
     * page that re-chose under the runner's finger every time a Run landed would move the course out
     * from under them.
     *
     * Courses never run are simply absent — grouped rows only exist where a row was found — so the
     * caller reads "not in this list" as "never run", which is what it means.
     */
    @Query(
        "SELECT ranAlongRouteId AS routeId, MAX(startTime) AS lastRunStartTime FROM sessions " +
            "WHERE ranAlongRouteId IN (:routeIds) AND endTime > 0 AND isSimulationRun = 0 " +
            "GROUP BY ranAlongRouteId"
    )
    suspend fun lastRunOnRoutes(routeIds: List<Long>): List<RouteLastRunRow>

    /**
     * Recent Runs that actually measured ground, newest first — what a suggested distance is
     * derived from (#422).
     *
     * Every condition is here to keep a number out of the median that would move it without being
     * about the runner's pace:
     *
     * - `endTime > 0` — a Run still being recorded has covered part of its ground and none of its
     *   clock, so its pace is a number about a moment rather than about a session.
     * - `runMode = 'outdoor'` — a treadmill Run's distance is the console's word
     *   ([StatedBestEffort]) and its pace is whatever belt speed was set, which says nothing
     *   about how far the runner gets along a road.
     * - `distanceKm > 0` — an outdoor Run whose GPS never fixed measured no ground; dividing by it
     *   is dividing by nothing.
     * - `durationSeconds > 120` — the same two minutes the coach's reads use
     *   ([getLast3AiEligibleRunsOfStage]): a two-minute Run is a start that was abandoned, and its
     *   pace is the first two minutes of one. Written out rather than read from
     *   [STAGE_EVIDENCE_MIN_SECONDS], which is the Stage's evidence floor and not this pace read's.
     * - `isWalk = 0` — the runner's own word that they walked it (#275). A walked hour covers
     *   ground a run of the same hour would not, and suggesting a route off it under-shoots the
     *   session.
     * - `startTime <= :untilMillis` — a Run stamped *after* the moment of the read did not happen
     *   yet, and a clock corrected backwards is enough to leave one there (the same fact
     *   [SessionRepository.evaluateAndAdjustPlan] and the Progress curves already work around).
     *   Left in it would sort as the newest Run there is and hold one of the counted places
     *   ([com.example.runningapp.ui.ROUTE_SUGGESTION_RUNS_COUNTED]) until wall time caught up with
     *   it — days of suggestions bent by a pace from a Run that is not in the runner's past.
     *
     * `startTime BETWEEN :sinceMillis AND :untilMillis` is the recency window, and **both of its
     * ends belong to the caller** ([com.example.runningapp.ui.routeSuggestionSinceMillis], and the
     * same clock reading passed as [untilMillis]): what "recent" means is a rule about fitness
     * moving on, and where "now" is is a fact about the read, neither of them facts about the table.
     * The two ends are the same reading of the clock and not two, so no Run can fall between a
     * window that starts at one instant and ends at another.
     *
     * The bound is **the read's own clock and not the end of today**, because what is being kept out
     * is a timestamp that has not happened, not a date in the wrong calendar square: a clock nudged
     * back by ten minutes leaves a Run ten minutes in the future and still comfortably inside today,
     * and an end-of-day bound would admit it and be a bound about a time zone besides. The Progress
     * curves compare against the day because what they plot *is* a day; this compares against the
     * instant because what it takes is a sample.
     *
     * **`<=`, so a Run stamped in this very millisecond counts.** It is not in the future — the
     * lower bound is inclusive too, and a window closed at both ends is one no genuine Run falls out
     * of on a boundary. `<` would buy nothing it does not already have: a Run started this
     * millisecond has no `endTime` and no two minutes of clock, so `endTime > 0` and
     * `durationSeconds > 120` have already refused it, while the row it *could* still cost is a real
     * finished Run whose write landed a millisecond before a clock read that came back a millisecond
     * behind it.
     *
     * No LIMIT, and the caller takes the newest few it wants *of the kind it is asking about*. A
     * LIMIT here would count Runs of every kind towards a bound that only one kind spends, so a
     * runner with a busy fortnight of Quality Runs would have their Long Runs fall off the end of a
     * list that never mentions kinds.
     */
    @Query(
        """
        SELECT id AS sessionId, ranUnderStageId, ranUnderWorkoutId, durationSeconds, distanceKm
        FROM sessions
        WHERE endTime > 0
          AND startTime >= :sinceMillis
          AND startTime <= :untilMillis
          AND runMode = 'outdoor'
          AND distanceKm > 0
          AND durationSeconds > 120
          AND isWalk = 0
          AND isSimulationRun = 0
        ORDER BY startTime DESC
        """
    )
    suspend fun recentMeasuredRuns(sinceMillis: Long, untilMillis: Long): List<RunPaceRow>

    /**
     * Remembers that this Run went over this course — but only if it is not already remembered on
     * one (#420).
     *
     * The one thing that ever writes `ranAlongRouteId` outside START, and the caller is saving the
     * Run's own ground as a course ([com.example.runningapp.routes.RunRouteSaver]): the Run a course
     * was traced off is the plainest case of a Run on it, and without this every course Chris owns
     * would open with an empty history.
     *
     * **`ranAlongRouteId IS NULL` is in the write rather than in a read before it**, because that is
     * the whole of the promise the column makes: nothing moves it, it is what the Run set out to do
     * ([RunnerSession.ranAlongRouteId]). A Run that set out along course A and is later saved as a
     * course of its own keeps A — asked and then written, two taps could each find it null and the
     * second would overwrite the first's answer.
     *
     * @return 1 where the Run was remembered here, 0 where it already named a course — or is gone.
     */
    @Query(REMEMBER_RUN_ALONG_ROUTE)
    suspend fun rememberRunAlongRoute(sessionId: Long, routeId: Long): Int

    /** Finished outdoor runs whose moving time has not been computed yet (#163 backfill). */
    @Query("SELECT id FROM sessions WHERE movingTimeSeconds IS NULL AND endTime > 0 AND runMode = 'outdoor' ORDER BY startTime DESC")
    suspend fun getSessionIdsMissingMovingTime(): List<Long>

    @Query("UPDATE sessions SET movingTimeSeconds = :movingTimeSeconds, avgPaceMinPerKm = :avgPaceMinPerKm, $ADVANCE_LAST_CHANGED WHERE id = :sessionId")
    suspend fun setMovingTime(sessionId: Long, movingTimeSeconds: Long, avgPaceMinPerKm: Double)

    /**
     * Finished Runs nobody has measured against the record book yet (#210).
     *
     * `endTime > 0` for the same reason every other query here reads it that way: a Run still being
     * recorded has nothing to score, and will score itself when it finishes. Oldest first, so a
     * history being paid off in one pass is scored in the order it was run.
     */
    @Query(RUNS_OWING_RECORD_SCORING_SQL)
    suspend fun getSessionIdsMissingRecordScoring(): List<Long>

    /** Marks one Run as measured against the book — written only after its scoring has landed. */
    @Query("UPDATE sessions SET recordsScored = 1 WHERE id = :sessionId")
    suspend fun setRecordsScored(sessionId: Long)

    /**
     * Whether any finished Run in history still owes the record book a scoring, watched (#76).
     *
     * The same list as [getSessionIdsMissingRecordScoring], asked as a yes or no and watched rather
     * than read once, because it is a question about the *rest* of history: a claim scored for some
     * other Run can push this one off a top ten, and a Run Summary is written once and kept for
     * ever. This Run's own mark says the scoring of it is done; this says the scoring of everything
     * it is ranked against is.
     */
    @Query(ANY_RECORD_SCORING_OWED_SQL)
    fun anyRecordScoringOwedFlow(): Flow<Boolean>

    /**
     * Finished Runs nobody has put to the Segments yet (#70) — read the same way, and for the same
     * reasons, as [getSessionIdsMissingRecordScoring] above.
     */
    @Query(RUNS_OWING_SEGMENT_TIMING_SQL)
    suspend fun getSessionIdsMissingSegmentTiming(): List<Long>

    /** Marks one Run as walked against the Segments — written only after that walk has landed. */
    @Query("UPDATE sessions SET segmentsTimed = 1 WHERE id = :sessionId")
    suspend fun setSegmentsTimed(sessionId: Long)

    /**
     * Whether any finished Run in history still owes the Segments a walk, watched (#76).
     *
     * The same list as [getSessionIdsMissingSegmentTiming], asked as a yes or no and watched rather
     * than read once, because it is a question about the *rest* of history: a Segment effort timed
     * for some other Run can take the medal off this one, and a Run Summary is written once and kept
     * for ever. This Run's own mark says the walk of it is done; this says the walk of everything it
     * is placed against is.
     */
    @Query(ANY_SEGMENT_TIMING_OWED_SQL)
    fun anySegmentTimingOwedFlow(): Flow<Boolean>

    /**
     * Finished Runs nobody has taken the shape of yet (#73) — the launch pass's work list.
     *
     * The debt is the absence of a row rather than a column on this one, which is what the two
     * lists above use. A shape is a fact *about the Run alone*, so there is exactly one row per Run
     * and its existence is the whole record that the Run has been measured — including for the Runs
     * that hold no shape at all, whose row says so ([RunShapeRow.shape]). A column here would be a
     * second copy of that, free to disagree with the table it describes.
     *
     * Oldest first, so a history being measured in one pass fills in the order it was run.
     */
    @Query(
        """
        SELECT id FROM sessions
        WHERE endTime > 0 AND id NOT IN (SELECT sessionId FROM run_shapes)
        ORDER BY startTime ASC
        """
    )
    suspend fun getSessionIdsMissingRunShapes(): List<Long>

    /**
     * Whether any finished Run in history is still owed a shape, watched (#76).
     *
     * The sibling of [anySegmentTimingOwedFlow] above and there for its reason. A Run's group is
     * every Run shaped like it, so a shape taken for some other Run changes what this one's summary
     * would say about how often the route has been run — and on the first launch after shaping
     * shipped, the whole of history is owed one.
     */
    @Query(
        """
        SELECT EXISTS(
            SELECT 1 FROM sessions
            WHERE endTime > 0 AND id NOT IN (SELECT sessionId FROM run_shapes)
        )
        """
    )
    fun anyRunShapeOwedFlow(): Flow<Boolean>

    /**
     * Writes down that a Run owes the Segments a walk again (#70) — the sibling of
     * [clearRecordsScored] below, and there for the same reason.
     *
     * A Run is marked timed once and never revisited, so the mark is a trap for anything that
     * changes what the Run is worth to a leaderboard *after* it was set. Marking one a Walk is
     * exactly that: the mark is stored, and a re-timing that is then killed or throws leaves a Walk
     * holding times on Segments it no longer contests, or an unmarked Run holding none — and the
     * launch pass, reading `segmentsTimed = 0`, would walk straight past it for ever. Lifted before
     * the mark changes and handed back only by [setSegmentsTimed] once the whole walk has returned,
     * so every way the work can end short leaves the debt standing for the next launch to pay.
     */
    @Query("UPDATE sessions SET segmentsTimed = 0 WHERE id = :sessionId")
    suspend fun clearSegmentsTimed(sessionId: Long)

    /**
     * Writes down that a Run owes the record book a scoring again (#282).
     *
     * A Run is marked scored once and never revisited, which is what makes the mark worth having —
     * and what makes it a trap for anything that changes what the Run is worth *after* it was set.
     * A statement told to a Run already carrying the mark is exactly that: the claim is stored, and
     * a scoring that is then killed or throws leaves a medal nobody will ever go back for. Lifted
     * before the change and handed back only once the book has taken it, so every way the work can
     * end short leaves the debt standing for the next launch to pay.
     */
    @Query("UPDATE sessions SET recordsScored = 0 WHERE id = :sessionId")
    suspend fun clearRecordsScored(sessionId: Long)

    /**
     * Marks the Runs a whole-history rebuild measured (#210, #50).
     *
     * The seeding pass measures every stored Run at once, so the debt every one of them carried is
     * paid by the same book — but only the Runs it actually read. A Run that finished after it read
     * history is not on this list: it scores itself, and if that scoring was missed the debt is
     * still its own to owe.
     */
    @Query("UPDATE sessions SET recordsScored = 1 WHERE id IN (:sessionIds)")
    suspend fun setRecordsScoredForSessions(sessionIds: List<Long>)

    /**
     * Finished Runs whose Stage nobody has settled yet (#297) — see [RunnerSession.stageSettled].
     *
     * `endTime > 0` as everywhere else here: a Run still being recorded has no Best Effort to judge
     * and settles itself when it finishes. Oldest first, so a launch paying more than one debt puts
     * the Runs to the rule in the order they were run — which is the order the Stages moved in.
     */
    @Query(RUNS_OWING_A_STAGE_SETTLEMENT)
    suspend fun getSessionIdsOwingStageSettlement(): List<Long>

    /** Closes a Run's Stage question — written only once the settlement has returned. */
    @Query("UPDATE sessions SET stageSettled = 1 WHERE id = :sessionId")
    suspend fun setStageSettled(sessionId: Long)

    /**
     * Reopens a Run's Stage question — the rule and every reason for it are on
     * [HAND_THE_STAGE_QUESTION_BACK] (#383). Called through
     * [SessionRepository.handTheStageQuestionBack], which is the only door.
     */
    @Query(HAND_THE_STAGE_QUESTION_BACK)
    suspend fun setStageUnsettled(sessionId: Long)

    /**
     * Writes a Stated Distance and the pace that follows from it (#231).
     *
     * The two together, because pace is quoted from the stored column in the archive and the export:
     * a distance written without it would leave a Run reading as fast as it did when it had gone
     * nowhere. Zero is how a distance is withdrawn, which is the same zero a Run nobody stated one
     * for has carried all along.
     */
    @Query("UPDATE sessions SET distanceKm = :distanceKm, avgPaceMinPerKm = :avgPaceMinPerKm, $ADVANCE_LAST_CHANGED WHERE id = :sessionId")
    suspend fun setStatedDistance(sessionId: Long, distanceKm: Double, avgPaceMinPerKm: Double)

    @Query("UPDATE sessions SET perceivedEffort = :effort, sessionNote = :note, $ADVANCE_LAST_CHANGED WHERE id = :sessionId")
    suspend fun updateFeelFeedback(sessionId: Long, effort: Int?, note: String?)

    /**
     * Marks a Run as a Walk, or takes the mark back (#275) — see [RunnerSession.isWalk].
     *
     * Its own statement rather than a column on [updateFeelFeedback], though both are written from
     * the same two screens: a feel and a note are words kept beside a Run, and this changes what the
     * Run is worth to the record book and to the curves. Only [SessionRepository.markAsWalk] should
     * call it, because the mend that has to follow is half of the act.
     */
    @Query(
        SET_IS_WALK
    )
    suspend fun setIsWalk(
        sessionId: Long,
        isWalk: Boolean,
        changedAt: Long = System.currentTimeMillis()
    )

    @Query(
        """
        UPDATE sessions
        SET weatherTempC = :tempC,
            weatherFeelsLikeC = :feelsLikeC,
            weatherHumidityPercent = :humidityPercent,
            weatherWindSpeedKmh = :windSpeedKmh,
            weatherConditionCode = :conditionCode,
            $ADVANCE_LAST_CHANGED
        WHERE id = :sessionId
        """
    )
    suspend fun updateWeather(
        sessionId: Long,
        tempC: Double,
        feelsLikeC: Double,
        humidityPercent: Int,
        windSpeedKmh: Double,
        conditionCode: Int
    )

    /**
     * Every Run still owed the weather it was run in, newest first — see [RUNS_OWED_WEATHER_SQL]
     * for which Runs those are and where each one's position is taken from (#81).
     */
    @Query(RUNS_OWED_WEATHER_SQL)
    suspend fun getRunsOwedWeather(): List<WeatherFillTarget>

    @Query("SELECT * FROM sessions WHERE id = :sessionId")
    fun getSessionByIdFlow(sessionId: Long): Flow<RunnerSession?>

    /**
     * The last three Runs the coach may judge a Stage on: finished, long enough to mean something,
     * shareable — and recorded under that Stage (#234).
     *
     * A Run carrying no Stage is not a match, so history recorded before v25 answers no
     * requirement at all — see [RunnerSession.ranUnderStageId] for why that is the safe side to be
     * wrong on. There is deliberately no unfiltered twin of this query: the last three Runs full
     * stop is the read the ticket was about.
     */
    @Query(
        """
        SELECT * FROM sessions
        WHERE endTime > 0
          AND durationSeconds > $STAGE_EVIDENCE_MIN_SECONDS
          AND includeInAiTraining = 1
          AND isSimulationRun = 0
          AND ranUnderStageId = :stageId
        ORDER BY startTime DESC
        LIMIT 3
        """
    )
    suspend fun getLast3AiEligibleRunsOfStage(stageId: String): List<RunnerSession>

    /**
     * The day every qualifying Run of a Stage fell on, and its seconds in each zone — the Stage's
     * training record (#289, #528).
     *
     * The same Run this app will let a Stage be graduated on, and no other. Beside
     * [getLast3AiEligibleRunsOfStage]'s four conditions it adds the two that decide whether a Run
     * followed a structure the runner did not later call a walk (#275) — the same question
     * `SessionRepository.isStageEvidence` asks of the three shown Runs, asked here of the whole
     * Stage instead of the last three.
     *
     * Asked of *stored* rows, which is the one way the two can still differ: the Run that has just
     * finished may not have had the finish sheet's answers written to it yet, and the sheet is where
     * a Walk is marked. `getAiTrainingContext` closes that by dropping the just-finished Run from
     * this list when the row it was handed says it is no longer evidence.
     *
     * Unbounded on purpose. A LIMIT here would be a second keyhole in front of the fix for the first
     * one: what this answers is how long the runner has been training in this Stage, and a bound
     * would silently shorten it. The projection is a handful of columns, and a Stage holds a season
     * of Runs at most.
     */
    @Query(
        """
        SELECT id, startTime, ranAtUtcOffsetSeconds,
               zone1Seconds, zone2Seconds, zone3Seconds, zone4Seconds, zone5Seconds FROM sessions
        WHERE endTime > 0
          AND durationSeconds > $STAGE_EVIDENCE_MIN_SECONDS
          AND includeInAiTraining = 1
          AND isSimulationRun = 0
          AND ranUnderStageId = :stageId
          AND isRunWalkMode = 1
          AND isWalk = 0
        ORDER BY startTime ASC
        """
    )
    suspend fun getAiEvidenceRunDaysOfStage(stageId: String): List<StageEvidenceDayProjection>

    /**
     * Which of [sessionIds] the coach was allowed to be shown, asked while the rows are still there
     * (#156).
     *
     * Only the sharing flag, and deliberately not the rest of [getLast3AiEligibleRunsOfStage]'s
     * filter. It answers "could this Run have fed the coach at all", which a delete asks about a Run
     * whose Stage may since have been graduated and whose Prescription is still standing; the
     * Prescription's own record of what it stood on is what narrows it from there.
     */
    @Query(AI_ELIGIBLE_IDS_IN_SQL)
    suspend fun getAiEligibleIdsIn(sessionIds: List<Long>): List<Long>

    @Query("SELECT * FROM sessions WHERE endTime > 0 ORDER BY endTime DESC LIMIT 1")
    suspend fun getMostRecentFinalizedSession(): RunnerSession?

    /**
     * Every finished Run of any of [workoutIds] — the plan's Tests — newest first (#292). What the
     * date the three-week prompt counts from is derived from, off history rather than stored
     * (ADR 0001).
     *
     * Every Test of the plan and not only the Stage's own, because a Test is a 5 km run flat out
     * whichever Stage's Workout it was, and the runner who has just been graduated by one has
     * plainly tested today. Asked of the Stage's Workout alone, a graduation would silence the last
     * Test along with the Stage that offered it and the new Stage would ask for another the same
     * afternoon — which is the "test too often and the number measures noise" this exists to stop.
     *
     * The Run's *start*, because that is what places a Run on a calendar day everywhere else the
     * app counts days.
     *
     * Two conditions here and a third above the query. Finished, because a Run still going is not a
     * Test that was run. And not a Walk — a Walk completes no prescribed Workout (CONTEXT.md) and is
     * worth no Best Effort, so it cannot be the test it did not take.
     *
     * How *much* of the Test was run is not asked here, because the answer differs per Workout and
     * SQL has no way to reach the plan: the rows come back with their durations and
     * [com.example.runningapp.training.wasRunFarEnough] settles it against each Test's own length.
     * A `durationSeconds > 120` would have admitted a 30-minute Test abandoned after two minutes and
     * cost the runner three weeks of prompting for a Test nobody ran (Codex P2).
     *
     * Newest first, so the caller stops at the first row that counts rather than sorting them.
     *
     * Deliberately not filtered on the Stage: a Workout id names one Workout of one Stage, and a
     * runner back for a second go at a Stage is running the same Test they ran the first time.
     * Passing or failing is not asked either — the effort was paid either way (#292).
     */
    @Query(
        """
        SELECT startTime, durationSeconds, distanceKm, ranUnderWorkoutId,
               ranAtUtcOffsetSeconds FROM sessions
        WHERE endTime > 0
          AND isWalk = 0
          AND isSimulationRun = 0
          AND ranUnderWorkoutId IN (:workoutIds)
        ORDER BY startTime DESC
        """
    )
    fun getCompletedRunsOfWorkouts(workoutIds: List<String>): Flow<List<TestRunProjection>>

    /**
     * The biggest single session of the last 30 days, which the coach's prescription is held under.
     *
     * Walks are left out (#275). This is a ceiling on what the runner is asked to *run*, so it has
     * to be built from running: a two-hour walk would otherwise licence a two-hour workout for a
     * runner whose longest run is twenty minutes, and the guard would be lifted by the very
     * sessions it exists to protect a tired runner from.
     */
    @Query(
        """
        SELECT
            MAX(CASE WHEN distanceKm > 0 THEN distanceKm END) AS maxDistanceKm,
            MAX(durationSeconds) AS maxDurationSeconds
        FROM sessions
        WHERE endTime > 0
          AND isWalk = 0
          AND isSimulationRun = 0
          AND endTime >= :cutoffEpochMillis
        """
    )
    suspend fun getMaxSessionLoadLast30Days(cutoffEpochMillis: Long): MaxSessionLoad30dProjection

    /**
     * Finished runs only — `endTime > 0` is what finalized means here, as in the queries above.
     *
     * A run in progress must stay out of the one-shot retally (#112): the recorder finalizes it
     * from its own in-memory zone counters, so a retallied row would be overwritten anyway, and
     * the flag would be spent on a run that ends up inconsistent with it.
     */
    @Query("SELECT id FROM sessions WHERE endTime > 0")
    suspend fun getFinalizedSessionIds(): List<Long>

    /**
     * Re-derives what a finished Run is banded as — its zone seconds and, with them, what it cost.
     *
     * The two travel in one statement because they are read off the same beats against the same
     * zone edges (#61): a Run whose zone times move to new edges while its Effort Score stays on the
     * old ones would show a runner two numbers about one hour that no longer describe the same
     * seconds — the very thing #99 says must agree by construction.
     *
     * A Run that has no Score keeps none. Scoring history is the backfill's job (#62), and a
     * re-tally that quietly scored some of it would leave that pass unable to tell what it had
     * already reached from what it had not.
     *
     * The Reserve travels in the same statement for the same reason the Score does (#228): after
     * this the Run really is banded on it, and a row whose stored pair still named the Reserve it
     * *used* to be on would send its route map and its zone bars to two different answers. This is
     * the one writer that moves a finished Run from one Reserve to another, so it is the one place
     * the stamp has to follow.
     *
     * Stamped unconditionally, unlike the Score: a Run with no beats to re-band still has five zone
     * seconds — all of them zero — and they are as true of the new Reserve as of the old.
     */
    @Query(
        """
        UPDATE sessions
        SET zone1Seconds = :zone1,
            zone2Seconds = :zone2,
            zone3Seconds = :zone3,
            zone4Seconds = :zone4,
            zone5Seconds = :zone5,
            effortScore = CASE WHEN effortScore IS NULL THEN NULL ELSE :effortScore END,
            bandedOnMaxHr = :bandedOnMaxHr,
            bandedOnRestingHr = :bandedOnRestingHr,
            $ADVANCE_LAST_CHANGED
        WHERE id = :sessionId
        """
    )
    suspend fun updateZoneSecondsAndEffort(
        sessionId: Long,
        zone1: Long,
        zone2: Long,
        zone3: Long,
        zone4: Long,
        zone5: Long,
        effortScore: Int?,
        bandedOnMaxHr: Int,
        bandedOnRestingHr: Int
    )

    /**
     * The finished Runs that have no Effort Score yet — the backfill's work list (#62).
     *
     * Re-derived from the rows themselves rather than tracked in a flag, which is what makes the
     * pass resumable: a process killed half way through leaves the Runs it reached scored and the
     * rest still on this list, so the next launch picks up exactly where it stopped without anything
     * having to have been written down.
     *
     * Newest first, so a history too long to finish in one launch is scored from the end the runner
     * is actually looking at.
     *
     * A Run that recorded no beats has no Score to compute and stays on this list for ever. That
     * costs one read of its (empty) samples per launch and nothing else — see
     * [SessionRepository.backfillEffortScores] for why that is preferred to storing a zero.
     */
    @Query("SELECT id FROM sessions WHERE endTime > 0 AND effortScore IS NULL ORDER BY startTime DESC")
    suspend fun getSessionIdsMissingEffort(): List<Long>

    /**
     * Stores what a finished Run cost, on its own (#62).
     *
     * Unconditional, unlike [updateZoneSecondsAndEffort], which moves a Score only where one already
     * exists: this is the one place a Score is written where there was none.
     */
    @Query("UPDATE sessions SET effortScore = :effortScore, $ADVANCE_LAST_CHANGED WHERE id = :sessionId")
    suspend fun setEffortScore(sessionId: Long, effortScore: Int)

    /**
     * Every scored Run in history, oldest first — the whole input to the Fitness and Fatigue
     * curves (#63).
     *
     * The whole history and not a window of it, however short a range the Progress screen is showing:
     * a 42-day average of the last three months would start from zero three months ago and read as a
     * runner who has just taken up running. The window is applied to the drawn curve, not to what it
     * is built from.
     *
     * A Run with no Score is left out rather than counted as zero, which is the same distinction the
     * backfill makes (#62): no Score means nothing was measured, and a day of unmeasured training is
     * not a day of rest. Runs still in progress are out too, as everywhere else, by `endTime > 0`.
     *
     * A stream, so a Score arriving from the backfill redraws the curves under the runner rather than
     * waiting for the screen to be left and re-entered.
     *
     * A Simulation Run is left out (#560): its heart rate was made up, so its Score is no load.
     */
    @Query(SCORED_RUNS_SQL)
    fun getScoredRunsFlow(): Flow<List<ScoredRunProjection>>

    /**
     * Every finished Run in history, oldest first, as the Running snapshot reads it (#563): its
     * permanent [RunnerSession.runId], when it ran and ended, its Score (null with no heart rate) and
     * its Walk mark. Deleted Runs are not in `sessions` at all, so no tombstone reaches the snapshot.
     *
     * A Simulation Run is left out, as from [getScoredRunsFlow] (#560): the Gym app's Fatigue and its
     * list of Runs count nothing a test run did.
     */
    @Query(SNAPSHOT_RUNS_SQL)
    suspend fun snapshotRuns(): List<SnapshotRunProjection>

    /**
     * Every finished Run in history, oldest first — what the weekly volume bars are totalled from
     * (#64).
     *
     * Every finished Run and not only the scored ones, unlike [getScoredRunsFlow]: a Run recorded
     * without a Strap has no Effort Score to give, but it still covered ground and still took an
     * hour, and a week that leaves it out is not the week the runner ran.
     *
     * The whole history rather than the range showing, for the plainer reason this time — the
     * window is a filter over the weeks, so switching range is not another trip to the database.
     *
     * A Simulation Run is left out, as from [getScoredRunsFlow] (#560).
     */
    @Query(RUN_VOLUMES_SQL)
    fun getRunVolumesFlow(): Flow<List<RunVolumeProjection>>

    @Query("DELETE FROM sessions WHERE id = :sessionId")
    suspend fun deleteSessionById(sessionId: Long)

    /**
     * Takes away the row of a Run that never recorded a second, and asks whether it was one in the
     * same breath (#314).
     *
     * One statement rather than a read and then a delete because the two would be a decision taken
     * about a row that can still change underneath it. The teardown that calls this has waited for
     * every writer it knows of, but those waits are bounded: a drain that gives up
     * ([SCOPE_DRAIN_PASSES]) or a fix arriving from a looper that was asked to quit and never
     * joined leaves a producer that can still commit — and a sample landing between a check and a
     * delete is a Run deleted with its record inside it, children and all.
     *
     * The conditions are the whole of what makes a row un-rebuildable: still unfinished, and with
     * neither a sample nor a fix against it. SQLite evaluates them and the delete as one statement,
     * so a write that lands first is seen and the row is left alone, and one that lands after is a
     * write to a row that is gone — which the foreign keys refuse. There is no order of arrivals
     * that deletes a Run with a record.
     *
     * @return the number of rows taken away: 1 if this was such a Run, 0 if it was not.
     */
    @Query(DELETE_RUN_THAT_RECORDED_NOTHING)
    suspend fun deleteSessionIfItRecordedNothing(sessionId: Long): Int

    @Query("DELETE FROM sessions WHERE id IN (:sessionIds)")
    suspend fun deleteSessionsByIds(sessionIds: List<Long>)

    @Query("SELECT * FROM sessions WHERE id IN (:sessionIds)")
    suspend fun getSessionsByIds(sessionIds: List<Long>): List<RunnerSession>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTombstones(tombstones: List<RunTombstone>)

    @Query("SELECT * FROM run_tombstones ORDER BY lastChanged ASC")
    suspend fun getTombstones(): List<RunTombstone>

    /**
     * The runner's Delete (#562): a tombstone for each Run, then the rows, in one transaction — so
     * there is never a tombstone for a Run still in history, nor a Run gone with no tombstone.
     */
    @Transaction
    suspend fun tombstoneAndDelete(sessionIds: List<Long>, deletedAt: Long = System.currentTimeMillis()) {
        sessionIds.chunked(MAX_SESSION_IDS_PER_QUERY).forEach { chunk ->
            insertTombstones(getSessionsByIds(chunk).map { it.toTombstone(deletedAt) })
            deleteSessionsByIds(chunk)
        }
    }
}

fun RunnerSession.toTombstone(deletedAt: Long) = RunTombstone(
    runId = runId,
    sessionId = id,
    startTime = startTime,
    endTime = endTime,
    lastChanged = deletedAt,
    lastContents = com.google.gson.Gson().toJson(this),
)

@Dao
interface SampleDao {
    @Insert
    suspend fun insertSample(sample: HrSample)

    @Query("SELECT * FROM hr_samples WHERE sessionId = :sessionId ORDER BY elapsedSeconds ASC")
    fun getSamplesForSession(sessionId: Long): Flow<List<HrSample>>

    @Query("SELECT * FROM hr_samples WHERE sessionId = :sessionId ORDER BY elapsedSeconds ASC")
    suspend fun getSamplesForSessionOnce(sessionId: Long): List<HrSample>

    // Just the beats, for re-tallying zone seconds one run at a time (#112) — the full rows would
    // be an order of magnitude more memory for a number that only needs the BPM.
    @Query("SELECT rawBpm FROM hr_samples WHERE sessionId = :sessionId")
    suspend fun getRawBpmsForSession(sessionId: Long): List<Int>

    /**
     * The highest heart rate held for [heldForSeconds] recorded seconds across the whole of history,
     * or null where the phone has not recorded that many beats at all (#65).
     *
     * Read off `rawBpm` and never `smoothedBpm`, which is the column ADR 0011 wrote off: Runs
     * recorded before #161 carry a frozen or zero smoothed reading, and their raw feed is the part
     * that survived. Asking the wrong column would not merely be untidy — it understates the very
     * runner it is asking about, and it does so most for whoever has the longest history.
     *
     * The guard against a strap artefact is therefore the offset alone, and it has to be, because
     * a smoothed value is a five-second mean and would have carried one bad reading across five
     * rows unnoticed. Stepping past the first `heldForSeconds - 1` raw readings means the value
     * returned is one the strap reported that many times over, so a single wild sample — or two —
     * cannot be offered as anybody's maximum.
     *
     * Samples are banked once a second, so the offset counts seconds. Ordered by value rather than
     * grouped by Run, which allows those seconds to come from different Runs — a runner who touched
     * 181 in three separate Runs has been to 181 three times, which is if anything better evidence
     * than three consecutive seconds of it.
     */
    @Query("SELECT rawBpm FROM hr_samples ORDER BY rawBpm DESC LIMIT 1 OFFSET (:heldForSeconds - 1)")
    suspend fun getHighestSustainedBpm(heldForSeconds: Int): Int?
}

@Dao
interface TrackPointDao {
    @Insert
    suspend fun insertTrackPoint(trackPoint: TrackPoint)

    @Insert
    suspend fun insertTrackPoints(trackPoints: List<TrackPoint>)

    // Raw, unfiltered by accuracy — map-drawing callers should go through
    // SessionRepository.getTrackPointsForMap() instead so the #38 accuracy gate applies.
    @Query("SELECT * FROM track_points WHERE sessionId = :sessionId ORDER BY timestampMillis ASC")
    fun getTrackPointsForSession(sessionId: Long): Flow<List<TrackPoint>>

    @Query("SELECT * FROM track_points WHERE sessionId = :sessionId ORDER BY timestampMillis ASC")
    suspend fun getTrackPointsForSessionOnce(sessionId: Long): List<TrackPoint>

    /**
     * Which runs have a route at all, asked once rather than a run at a time (#85). A treadmill run
     * has none, and a GPX file of a run that went nowhere would be an empty file with a name.
     *
     * Gated the same way [SessionRepository.getTrackPointsForMap] gates the points themselves (#38),
     * because the two have to agree: a run whose every fix was too vague to trust has rows here but
     * nothing that survives to be written, and asking only whether rows exist would put a
     * point-less GPX in the archive for a run the Share sheet refuses to export.
     */
    @Query(
        "SELECT DISTINCT sessionId FROM track_points " +
            "WHERE source = '${TrackPointSource.BACKFILL}' " +
            "OR (horizontalAccuracyMeters IS NOT NULL " +
            "AND horizontalAccuracyMeters <= :accuracyThresholdMeters)"
    )
    suspend fun getSessionIdsWithTrackPoints(accuracyThresholdMeters: Double): List<Long>
}

@Dao
interface RunWalkIntervalStatDao {
    @Insert
    suspend fun insertIntervalStat(stat: RunWalkIntervalStat): Long

    @Insert
    suspend fun insertIntervalStats(stats: List<RunWalkIntervalStat>)

    @Query("SELECT * FROM run_walk_interval_stats WHERE sessionId = :sessionId ORDER BY intervalIndex ASC")
    fun getIntervalStatsForSessionFlow(sessionId: Long): Flow<List<RunWalkIntervalStat>>

    @Query("SELECT * FROM run_walk_interval_stats WHERE sessionId = :sessionId ORDER BY intervalIndex ASC")
    suspend fun getIntervalStatsForSession(sessionId: Long): List<RunWalkIntervalStat>

    /** Every Interval of every Run, for the archive (#85). Ordered so the file reads run by run. */
    @Query("SELECT * FROM run_walk_interval_stats ORDER BY sessionId ASC, intervalIndex ASC")
    suspend fun getAllIntervalStats(): List<RunWalkIntervalStat>
}

@Dao
interface RunPauseDao {
    @Insert
    suspend fun insertPause(pause: RunPause): Long

    /** Every Pause of one Run, in the order the Run took them (#328). */
    @Query("SELECT * FROM run_pauses WHERE sessionId = :sessionId ORDER BY startTimeMillis ASC")
    suspend fun getPausesForSession(sessionId: Long): List<RunPause>
}

@Database(
    entities = [
        RunnerSession::class,
        HrSample::class,
        RunWalkIntervalStat::class,
        TrackPoint::class,
        Achievement::class,
        Route::class,
        GoalRow::class,
        StatedBestEffort::class,
        RunPause::class,
        Segment::class,
        SegmentEffort::class,
        RunShapeRow::class,
        RouteShapeRow::class,
        RunEffortRow::class,
        RecordFillRow::class,
        RunSummaryRow::class,
        WalkMarkDebtRow::class,
        HistoryDebtRow::class,
        RunTombstone::class
    ],
    version = 47,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao
    abstract fun sampleDao(): SampleDao
    abstract fun runWalkIntervalStatDao(): RunWalkIntervalStatDao
    abstract fun trackPointDao(): TrackPointDao
    abstract fun achievementDao(): AchievementDao
    abstract fun routeDao(): RouteDao
    abstract fun goalDao(): GoalDao
    abstract fun statedBestEffortDao(): StatedBestEffortDao
    abstract fun runPauseDao(): RunPauseDao
    abstract fun segmentDao(): SegmentDao
    abstract fun segmentEffortDao(): SegmentEffortDao
    abstract fun runShapeDao(): RunShapeDao
    abstract fun routeShapeDao(): RouteShapeDao
    abstract fun runEffortDao(): RunEffortDao
    abstract fun recordFillDao(): RecordFillDao
    abstract fun runSummaryDao(): RunSummaryDao
    abstract fun walkMarkDebtDao(): WalkMarkDebtDao
    abstract fun historyDebtDao(): HistoryDebtDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        /**
         * [prepare] is whatever has to be true of the database file before anything reads it — the
         * restores at #86 and #119. It hangs off the *opening* of the file rather than off this
         * call, which is what keeps it off the main thread; [PreparingOpenHelper] is where that is
         * argued (#121).
         *
         * [hrProfileProvider] feeds the v12 → v13 zone recompute, which needs a heart-rate
         * profile that lives in DataStore rather than in the database. It is read lazily, from
         * inside the migration, so the settings read happens on Room's own thread and only on the
         * one launch that migrates — and after [prepare], which is what lets a restored archive's
         * own profile be the one the migration bands its runs against.
         */
        fun getDatabase(
            context: android.content.Context,
            prepare: () -> Unit,
            hrProfileProvider: () -> HrProfile
        ): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "running_app_db"
                )
                .openHelperFactory(
                    PreparingOpenHelperFactory(FrameworkSQLiteOpenHelperFactory(), prepare)
                )
                .addMigrations(*appDatabaseMigrations(hrProfileProvider))
                .build()
                INSTANCE = instance
                instance
            }
        }
    }
}

/**
 * Every migration this app knows, in one place because two callers have to agree on them.
 *
 * The second caller is the trial open a restore does before it swaps a picked backup in (#201): it
 * opens the staged copy with Room and lets these run against it, which is what turns "this file
 * looks like a database" into "this file provably becomes today's schema". A trial that ran a
 * different list from the live app would prove nothing about the launch that follows it, so there
 * is one list and both read it.
 *
 * [hrProfileProvider] is the v12 → v13 zone recompute's, and is the one thing here that differs
 * between the two callers: the live app supplies whichever profile belongs to the history being
 * opened, and the trial supplies the same one it would, so a v12 backup is banded in the trial
 * exactly as it will be in place.
 */
fun appDatabaseMigrations(hrProfileProvider: () -> HrProfile): Array<Migration> = arrayOf(
    MIGRATION_1_2,
    MIGRATION_2_3,
    MIGRATION_3_4,
    MIGRATION_4_5,
    MIGRATION_5_6,
    MIGRATION_6_7,
    MIGRATION_7_8,
    MIGRATION_8_9,
    MIGRATION_9_10,
    MIGRATION_10_11,
    MIGRATION_11_12,
    migration12To13(hrProfileProvider),
    MIGRATION_13_14,
    MIGRATION_14_15,
    MIGRATION_15_16,
    MIGRATION_16_17,
    MIGRATION_17_18,
    MIGRATION_18_19,
    MIGRATION_19_20,
    MIGRATION_20_21,
    MIGRATION_21_22,
    MIGRATION_22_23,
    MIGRATION_23_24,
    MIGRATION_24_25,
    MIGRATION_25_26,
    MIGRATION_26_27,
    MIGRATION_27_28,
    MIGRATION_28_29,
    MIGRATION_29_30,
    MIGRATION_30_31,
    MIGRATION_31_32,
    MIGRATION_32_33,
    MIGRATION_33_34,
    MIGRATION_34_35,
    MIGRATION_35_36,
    MIGRATION_36_37,
    MIGRATION_37_38,
    MIGRATION_38_39,
    MIGRATION_39_40,
    MIGRATION_40_41,
    MIGRATION_41_42,
    MIGRATION_42_43,
    MIGRATION_43_44,
    MIGRATION_44_45,
    MIGRATION_45_46,
    MIGRATION_46_47
)

/**
 * The one column a family needs, added empty (#421).
 *
 * `ADD COLUMN` with no `NOT NULL` and no default, which is the whole of the upgrade: every Route
 * already kept comes through it belonging to no family, which is exactly what was true of it before
 * — the runner had never been offered a family to put it in. Nothing is guessed from the names the
 * rows already carry ([Route.family] says why), so there is nothing else for this to do.
 *
 * Cheap in the way `MIGRATION_41_42` was not: no row is read and none is rewritten, so a library of
 * high-detail courses costs nothing here however big its lines are ([Route.polyline]).
 */
const val ADD_ROUTE_FAMILY_SQL = "ALTER TABLE routes ADD COLUMN family TEXT"

val MIGRATION_42_43 = object : Migration(42, 43) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(ADD_ROUTE_FAMILY_SQL)
    }
}

/**
 * The shapes saved courses are recognised by (#74).
 *
 * `run_shapes` at v36 exactly, on the other side of the same match, and with the same emptiness for a
 * debt: every course already in the library is owed a shape at the first launch after this, which is
 * the backfill the whole ticket rests on. A library shaped only from now on would leave every course
 * the runner already keeps opening on the empty page this exists to fill.
 *
 * Cheap here and paid later. Nothing is read and nothing is rewritten by the upgrade itself, so a
 * library of high-detail courses costs it nothing however big its lines are ([Route.polyline]); the
 * lines are read one at a time, off the main thread, by the pass that pays the debt
 * ([com.example.runningapp.routes.RouteShaping]).
 */
const val CREATE_ROUTE_SHAPES_SQL: String =
    """
        CREATE TABLE IF NOT EXISTS `route_shapes` (
            `routeId` INTEGER PRIMARY KEY NOT NULL,
            `shape` TEXT,
            `distanceMeters` REAL NOT NULL,
            FOREIGN KEY(`routeId`) REFERENCES `routes`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
        )
    """

val MIGRATION_43_44 = object : Migration(43, 44) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(CREATE_ROUTE_SHAPES_SQL)
    }
}

/**
 * The one bit a flipped course needs, added unset (#466).
 *
 * Every Route already kept comes through going the way it was saved, which is what was true of it
 * before — nobody had been offered a way to turn one round. No row is read and none is rewritten, so
 * a library of high-detail courses costs nothing here ([Route.polyline]).
 */
const val ADD_ROUTE_FLIPPED_SQL = "ALTER TABLE routes ADD COLUMN flipped INTEGER NOT NULL DEFAULT 0"

val MIGRATION_44_45 = object : Migration(44, 45) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(ADD_ROUTE_FLIPPED_SQL)
    }
}

/** The two identity columns, added empty, and the tombstones' table (#562). */
val ADD_RUN_IDENTITY_SQL: List<String> = listOf(
    "ALTER TABLE sessions ADD COLUMN runId TEXT NOT NULL DEFAULT ''",
    "ALTER TABLE sessions ADD COLUMN lastChanged INTEGER NOT NULL DEFAULT 0",
    """
        CREATE TABLE IF NOT EXISTS `run_tombstones` (
            `runId` TEXT NOT NULL,
            `sessionId` INTEGER NOT NULL,
            `startTime` INTEGER NOT NULL,
            `endTime` INTEGER NOT NULL,
            `lastChanged` INTEGER NOT NULL,
            `lastContents` TEXT NOT NULL,
            PRIMARY KEY(`runId`)
        )
    """.trimIndent(),
)

/** Only Runs with no id are named, so an id once given is never moved. */
const val RUNS_WITHOUT_ID_SQL = "SELECT id, startTime FROM sessions WHERE runId = ''"
const val SET_RUN_ID_SQL = "UPDATE sessions SET runId = ?, lastChanged = ? WHERE id = ?"
const val CREATE_RUN_ID_INDEX_SQL =
    "CREATE UNIQUE INDEX IF NOT EXISTS `index_sessions_runId` ON `sessions` (`runId`)"

/**
 * Every Run gets its permanent id (#562), named from its start time ([RunIdentity.backfill]), and
 * a last-changed time of now so the hub is sent each Run once.
 *
 * A pre-upgrade Archive is a v45 database, and restoring one runs this same migration over the same
 * start times: the same ids, so nothing the hub or the Gym app already knows comes back as a second
 * Run. An Archive taken after the upgrade already carries its ids and is not touched.
 */
val MIGRATION_45_46 = object : Migration(45, 46) {
    override fun migrate(database: SupportSQLiteDatabase) {
        ADD_RUN_IDENTITY_SQL.forEach { database.execSQL(it) }
        val rows = ArrayList<Pair<Long, Long>>()
        database.query(RUNS_WITHOUT_ID_SQL).use { c ->
            while (c.moveToNext()) rows += c.getLong(0) to c.getLong(1)
        }
        val now = System.currentTimeMillis()
        RunIdentity.backfill(rows).forEach { (id, runId) ->
            database.execSQL(SET_RUN_ID_SQL, arrayOf<Any>(runId, now, id))
        }
        database.execSQL(CREATE_RUN_ID_INDEX_SQL)
    }
}

/**
 * Adds the Simulation Run mark (#560) — see [RunnerSession.isSimulationRun].
 *
 * Every Run already kept comes through as a real one: nothing on a v46 row says Simulation was on,
 * and guessing would take a real Run out of the counts. No row is read and none is rewritten.
 */
const val ADD_SIMULATION_RUN_SQL =
    "ALTER TABLE sessions ADD COLUMN isSimulationRun INTEGER NOT NULL DEFAULT 0"

val MIGRATION_46_47 = object : Migration(46, 47) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(ADD_SIMULATION_RUN_SQL)
    }
}

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE sessions ADD COLUMN zone1Seconds INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE sessions ADD COLUMN zone2Seconds INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE sessions ADD COLUMN zone3Seconds INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE sessions ADD COLUMN zone4Seconds INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE sessions ADD COLUMN zone5Seconds INTEGER NOT NULL DEFAULT 0")
    }
}

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE sessions ADD COLUMN runMode TEXT NOT NULL DEFAULT 'treadmill'")
        database.execSQL("ALTER TABLE sessions ADD COLUMN distanceKm REAL NOT NULL DEFAULT 0.0")
        database.execSQL("ALTER TABLE sessions ADD COLUMN avgPaceMinPerKm REAL NOT NULL DEFAULT 0.0")
        
        database.execSQL("ALTER TABLE hr_samples ADD COLUMN latitude REAL")
        database.execSQL("ALTER TABLE hr_samples ADD COLUMN longitude REAL")
        database.execSQL("ALTER TABLE hr_samples ADD COLUMN paceMinPerKm REAL")
    }
}

val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE sessions ADD COLUMN noDataSeconds INTEGER NOT NULL DEFAULT 0")
    }
}

val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE sessions ADD COLUMN walkBreaksCount INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE sessions ADD COLUMN isRunWalkMode INTEGER NOT NULL DEFAULT 0")
    }
}

val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE sessions ADD COLUMN sessionType TEXT NOT NULL DEFAULT 'Run/Walk'")
    }
}

val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE sessions ADD COLUMN includeInAiTraining INTEGER NOT NULL DEFAULT 1")
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `run_walk_interval_stats` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `sessionId` INTEGER NOT NULL,
                `intervalIndex` INTEGER NOT NULL,
                `plannedDurationSeconds` INTEGER NOT NULL,
                `actualRunningDurationBeforeHrTriggerSeconds` INTEGER NOT NULL,
                `timeIntoIntervalWhenHrExceededCapSeconds` INTEGER,
                `hrTriggerEvents` INTEGER NOT NULL,
                `totalTimeSpentWalkingDuringRunIntervalSeconds` INTEGER NOT NULL,
                FOREIGN KEY(`sessionId`) REFERENCES `sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent()
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_run_walk_interval_stats_sessionId` ON `run_walk_interval_stats` (`sessionId`)"
        )
    }
}

val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            "ALTER TABLE run_walk_interval_stats ADD COLUMN avgHrAtTriggerInInterval REAL"
        )
        database.execSQL(
            "ALTER TABLE run_walk_interval_stats ADD COLUMN avgRecoverySecondsAfterTriggerInInterval REAL"
        )
    }
}

val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE sessions ADD COLUMN easyPlannedDurationSeconds INTEGER")
        database.execSQL("ALTER TABLE sessions ADD COLUMN easyActualDurationSeconds INTEGER")
        database.execSQL("ALTER TABLE sessions ADD COLUMN easyTotalJogSeconds INTEGER")
        database.execSQL("ALTER TABLE sessions ADD COLUMN easyTotalWalkSeconds INTEGER")
        database.execSQL("ALTER TABLE sessions ADD COLUMN easyJogPercent INTEGER")
        database.execSQL("ALTER TABLE sessions ADD COLUMN easyLongestJogBoutSeconds INTEGER")
        database.execSQL("ALTER TABLE sessions ADD COLUMN easyWalkInterruptions INTEGER")
        database.execSQL("ALTER TABLE sessions ADD COLUMN easyHrSummary TEXT")
        database.execSQL("ALTER TABLE sessions ADD COLUMN easyTimeAboveCapSeconds INTEGER")
        database.execSQL("ALTER TABLE sessions ADD COLUMN easyDataQualitySummary TEXT")
    }
}

val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE sessions ADD COLUMN perceivedEffort INTEGER")
        database.execSQL("ALTER TABLE sessions ADD COLUMN sessionNote TEXT")
    }
}

val MIGRATION_10_11 = object : Migration(10, 11) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE sessions ADD COLUMN startLatitude REAL")
        database.execSQL("ALTER TABLE sessions ADD COLUMN startLongitude REAL")
        database.execSQL("ALTER TABLE sessions ADD COLUMN weatherTempC REAL")
        database.execSQL("ALTER TABLE sessions ADD COLUMN weatherFeelsLikeC REAL")
        database.execSQL("ALTER TABLE sessions ADD COLUMN weatherHumidityPercent INTEGER")
        database.execSQL("ALTER TABLE sessions ADD COLUMN weatherWindSpeedKmh REAL")
        database.execSQL("ALTER TABLE sessions ADD COLUMN weatherConditionCode INTEGER")
    }
}

val MIGRATION_11_12 = object : Migration(11, 12) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `track_points` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `sessionId` INTEGER NOT NULL,
                `latitude` REAL NOT NULL,
                `longitude` REAL NOT NULL,
                `altitudeMeters` REAL,
                `horizontalAccuracyMeters` REAL,
                `verticalAccuracyMeters` REAL,
                `speedMps` REAL,
                `barometerPressureHpa` REAL,
                `timestampMillis` INTEGER NOT NULL,
                `source` TEXT NOT NULL,
                FOREIGN KEY(`sessionId`) REFERENCES `sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent()
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_track_points_sessionId` ON `track_points` (`sessionId`)"
        )
        backfillTrackPointsFromHrSamples(database)
    }
}

/**
 * Backfills historical hr_samples lat/lon breadcrumbs into track_points as BACKFILL rows,
 * skipping consecutive duplicate coordinates per session. Walks a Cursor rather than using a
 * SQL window function for the dedup, since window functions need SQLite 3.25+ and this app's
 * minSdk 26 devices can ship with older bundled SQLite.
 */
private fun backfillTrackPointsFromHrSamples(database: SupportSQLiteDatabase) {
    val cursor = database.query(
        """
        SELECT h.sessionId, h.latitude, h.longitude, h.elapsedSeconds, s.startTime
        FROM hr_samples h
        JOIN sessions s ON s.id = h.sessionId
        WHERE h.latitude IS NOT NULL AND h.longitude IS NOT NULL
        ORDER BY h.sessionId ASC, h.elapsedSeconds ASC
        """.trimIndent()
    )
    val insertStatement = database.compileStatement(
        """
        INSERT INTO track_points
            (sessionId, latitude, longitude, altitudeMeters, horizontalAccuracyMeters, verticalAccuracyMeters, speedMps, barometerPressureHpa, timestampMillis, source)
        VALUES (?, ?, ?, NULL, NULL, NULL, NULL, NULL, ?, 'BACKFILL')
        """.trimIndent()
    )
    cursor.use { c ->
        var lastSessionId: Long? = null
        var lastLatitude: Double? = null
        var lastLongitude: Double? = null
        while (c.moveToNext()) {
            val sessionId = c.getLong(0)
            val latitude = c.getDouble(1)
            val longitude = c.getDouble(2)
            val elapsedSeconds = c.getLong(3)
            val startTime = c.getLong(4)

            val isConsecutiveDuplicate = sessionId == lastSessionId &&
                latitude == lastLatitude &&
                longitude == lastLongitude
            if (!isConsecutiveDuplicate) {
                insertStatement.bindLong(1, sessionId)
                insertStatement.bindDouble(2, latitude)
                insertStatement.bindDouble(3, longitude)
                insertStatement.bindLong(4, startTime + elapsedSeconds * 1000)
                insertStatement.executeInsert()
                insertStatement.clearBindings()
            }
            lastSessionId = sessionId
            lastLatitude = latitude
            lastLongitude = longitude
        }
    }
}

/**
 * Drops `timeInTargetZoneSeconds`, adds `targetZone`, and recomputes every run's zone times under
 * the Max-HR-derived zone model (#93).
 *
 * Zone times were frozen at save under the old hybrid model, so **every** run in the database
 * carries wrong numbers — most visibly Zone 3 time mis-filed as Zone 4, which the old model's
 * invertible Zone 3 window produced whenever `zone2High >= 0.8 × maxHr`. The recompute is silent
 * by design (#97): it runs against a Max HR already in effect, so there is nothing to decide.
 *
 * This is a one-shot correction, not a freeze. #112 recomputes again on the first *deliberate*
 * Max HR set — the point at which the number stops being a placeholder — and every change after
 * that is future-only.
 *
 * [hrProfileProvider] is called here rather than closed over at construction so the DataStore read
 * happens on Room's own thread, and only on the launch that actually migrates.
 */
fun migration12To13(hrProfileProvider: () -> HrProfile) = object : Migration(12, 13) {
    override fun migrate(database: SupportSQLiteDatabase) {
        // SQLite gained ALTER TABLE ... DROP COLUMN in 3.35, but minSdk 26 devices ship far older,
        // so dropping a column means rebuilding the table. Safe despite hr_samples, track_points
        // and run_walk_interval_stats all carrying FKs to sessions: Room runs migrations before it
        // turns foreign_keys on, and with the pragma off SQLite leaves other tables' REFERENCES
        // clauses untouched across the DROP/RENAME. Same shape Room's own auto-migrations emit.
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `sessions_new` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `startTime` INTEGER NOT NULL,
                `endTime` INTEGER NOT NULL,
                `durationSeconds` INTEGER NOT NULL,
                `avgBpm` INTEGER NOT NULL,
                `maxBpm` INTEGER NOT NULL,
                `targetZone` INTEGER NOT NULL,
                `zone1Seconds` INTEGER NOT NULL,
                `zone2Seconds` INTEGER NOT NULL,
                `zone3Seconds` INTEGER NOT NULL,
                `zone4Seconds` INTEGER NOT NULL,
                `zone5Seconds` INTEGER NOT NULL,
                `runMode` TEXT NOT NULL,
                `distanceKm` REAL NOT NULL,
                `avgPaceMinPerKm` REAL NOT NULL,
                `noDataSeconds` INTEGER NOT NULL,
                `walkBreaksCount` INTEGER NOT NULL,
                `isRunWalkMode` INTEGER NOT NULL,
                `sessionType` TEXT NOT NULL,
                `includeInAiTraining` INTEGER NOT NULL,
                `easyPlannedDurationSeconds` INTEGER,
                `easyActualDurationSeconds` INTEGER,
                `easyTotalJogSeconds` INTEGER,
                `easyTotalWalkSeconds` INTEGER,
                `easyJogPercent` INTEGER,
                `easyLongestJogBoutSeconds` INTEGER,
                `easyWalkInterruptions` INTEGER,
                `easyHrSummary` TEXT,
                `easyTimeAboveCapSeconds` INTEGER,
                `easyDataQualitySummary` TEXT,
                `perceivedEffort` INTEGER,
                `sessionNote` TEXT,
                `startLatitude` REAL,
                `startLongitude` REAL,
                `weatherTempC` REAL,
                `weatherFeelsLikeC` REAL,
                `weatherHumidityPercent` INTEGER,
                `weatherWindSpeedKmh` REAL,
                `weatherConditionCode` INTEGER
            )
            """.trimIndent()
        )
        // Every past run is declared targetZone = 2: their target was a BPM band, not a zone, so
        // the real value is unreconstructible — but the old default band (120-140) was aiming at
        // easy/Z2 anyway (#97). A literal, not HrZone.DEFAULT_TARGET: this is a statement about
        // history, which must not move if the default ever does.
        database.execSQL(
            """
            INSERT INTO `sessions_new` (
                id, startTime, endTime, durationSeconds, avgBpm, maxBpm, targetZone,
                zone1Seconds, zone2Seconds, zone3Seconds, zone4Seconds, zone5Seconds,
                runMode, distanceKm, avgPaceMinPerKm, noDataSeconds, walkBreaksCount,
                isRunWalkMode, sessionType, includeInAiTraining,
                easyPlannedDurationSeconds, easyActualDurationSeconds, easyTotalJogSeconds,
                easyTotalWalkSeconds, easyJogPercent, easyLongestJogBoutSeconds,
                easyWalkInterruptions, easyHrSummary, easyTimeAboveCapSeconds,
                easyDataQualitySummary, perceivedEffort, sessionNote, startLatitude,
                startLongitude, weatherTempC, weatherFeelsLikeC, weatherHumidityPercent,
                weatherWindSpeedKmh, weatherConditionCode
            )
            SELECT
                id, startTime, endTime, durationSeconds, avgBpm, maxBpm, 2,
                zone1Seconds, zone2Seconds, zone3Seconds, zone4Seconds, zone5Seconds,
                runMode, distanceKm, avgPaceMinPerKm, noDataSeconds, walkBreaksCount,
                isRunWalkMode, sessionType, includeInAiTraining,
                easyPlannedDurationSeconds, easyActualDurationSeconds, easyTotalJogSeconds,
                easyTotalWalkSeconds, easyJogPercent, easyLongestJogBoutSeconds,
                easyWalkInterruptions, easyHrSummary, easyTimeAboveCapSeconds,
                easyDataQualitySummary, perceivedEffort, sessionNote, startLatitude,
                startLongitude, weatherTempC, weatherFeelsLikeC, weatherHumidityPercent,
                weatherWindSpeedKmh, weatherConditionCode
            FROM `sessions`
            """.trimIndent()
        )
        database.execSQL("DROP TABLE `sessions`")
        database.execSQL("ALTER TABLE `sessions_new` RENAME TO `sessions`")

        recomputeZoneSecondsFromHrSamples(database, hrProfileProvider())
    }
}

/**
 * Re-tallies each session's zone seconds from its stored `hr_samples` rows.
 *
 * The tally is exact rather than an estimate: the recorder writes exactly one sample per second
 * of the run, and only when BPM > 0 — the same condition under which it banked a second of zone
 * time. So counting samples per zone reproduces what the run would have recorded had the new
 * model been in force. Seconds with no HR signal have no row and gain no zone time, leaving the
 * existing `noDataSeconds` figure meaningful and unfabricated.
 *
 * Walks a Cursor and derives in Kotlin rather than binning in SQL, following
 * [backfillTrackPointsFromHrSamples]: this keeps [hrZoneOf] the app's one classifier, and the
 * arithmetic off SQLite versions that predate window functions.
 */
private fun recomputeZoneSecondsFromHrSamples(database: SupportSQLiteDatabase, profile: HrProfile) {
    // Zero first so the tally below is a replacement rather than a correction: a run whose samples
    // are all gone must end up with no zone time, not with its old numbers left standing.
    database.execSQL(
        "UPDATE sessions SET zone1Seconds = 0, zone2Seconds = 0, zone3Seconds = 0, zone4Seconds = 0, zone5Seconds = 0"
    )
    val cursor = database.query(
        """
        SELECT sessionId, rawBpm
        FROM hr_samples
        ORDER BY sessionId ASC
        """.trimIndent()
    )
    val updateStatement = database.compileStatement(
        """
        UPDATE sessions
        SET zone1Seconds = ?, zone2Seconds = ?, zone3Seconds = ?, zone4Seconds = ?, zone5Seconds = ?
        WHERE id = ?
        """.trimIndent()
    )

    fun flush(sessionId: Long, zoneSeconds: LongArray) {
        zoneSeconds.forEachIndexed { index, seconds ->
            updateStatement.bindLong(index + 1, seconds)
        }
        updateStatement.bindLong(6, sessionId)
        updateStatement.executeUpdateDelete()
        updateStatement.clearBindings()
    }

    cursor.use { c ->
        var currentSessionId: Long? = null
        val zoneSeconds = LongArray(5)
        while (c.moveToNext()) {
            val sessionId = c.getLong(0)
            if (sessionId != currentSessionId) {
                currentSessionId?.let { flush(it, zoneSeconds) }
                currentSessionId = sessionId
                zoneSeconds.fill(0L)
            }
            val zone = hrZoneOf(c.getInt(1), profile)
            if (zone != null) {
                val index = zone.number - 1
                zoneSeconds[index] = zoneSeconds[index] + 1L
            }
        }
        currentSessionId?.let { flush(it, zoneSeconds) }
    }
}

/**
 * Rebuilds [RunnerSession.isRunWalkMode] from hard interval evidence for runs recorded before it
 * became the run's own run/walk flag (#107).
 *
 * Before #107 `isRunWalkMode` was written straight from the separate `runWalkCoachEnabled` setting
 * (`finalIsRunWalkMode = currentSettings.runWalkCoachEnabled`), independent of what the run actually
 * was. The new code treats the flag as the structured-workout truth for AI context and metrics, so
 * on upgraded databases it is wrong in both directions:
 *  - False positive: a run recorded with the coach toggle on but which never ran intervals has
 *    `isRunWalkMode = 1`, which read as a structured run it never was. At the time this also gated
 *    `evaluateAndAdjustPlan`, so such a row as the latest finalized session would send a non-plan run
 *    to Gemini and adjust or graduate the plan; that gate is a Run's Run Type now (#176), and the flag
 *    is only the record's own label and its metrics.
 *  - False negative: a real run/walk run recorded with the toggle off has `isRunWalkMode = 0`.
 *
 * The one durable, trustworthy signal is `run_walk_interval_stats`: those rows are written only when
 * a run actually executed run/walk intervals. So the flag is set from their presence and cleared
 * everywhere else. `sessionType` is deliberately NOT used — its column default backfilled every
 * pre-column row to "Run/Walk", so keying off that label would promote genuine open runs. A run/walk
 * run with no interval rows has no interval evidence to preserve anyway (`buildRunWalkMetrics`
 * returns null), so clearing it is safe. This runs once at the 13→14 upgrade when every row predates
 * #107, and new runs set the flag correctly at insert. Dropping the dead `sessionType`/`easy*`
 * columns lands in [MIGRATION_14_15]; the fuller analytics reconciliation stays with the analytics
 * cluster.
 */
val MIGRATION_13_14 = object : Migration(13, 14) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            """
            UPDATE sessions
            SET isRunWalkMode = CASE
                WHEN id IN (SELECT DISTINCT sessionId FROM run_walk_interval_stats) THEN 1
                ELSE 0
            END
            """.trimIndent()
        )
    }
}

/**
 * Drops `sessionType` and the ten `easy*` columns — the last physical remains of the four session
 * types (#107), carried here by #113.
 *
 * Both were dead before this: `sessionType` was replaced as the run/walk truth by `isRunWalkMode`
 * in [MIGRATION_13_14], which also records *why* the label could never be trusted, and the `easy*`
 * columns belonged to Easy Fixed Duration, a mode that no longer exists. Nothing reads either.
 * Leaving them would keep a column that says "Run/Walk" beside runs the app now knows were open
 * runs — a stored contradiction waiting to be believed by whatever reads the table next.
 *
 * A table rebuild for the same reason [migration12To13] needed one: minSdk 26 devices ship SQLite
 * older than 3.35, so `ALTER TABLE ... DROP COLUMN` is not available. Same shape, same safety
 * argument about the three tables holding foreign keys into `sessions` — Room runs migrations with
 * `foreign_keys` off, so their REFERENCES clauses survive the DROP/RENAME untouched. Every
 * surviving column is copied value-for-value: this migration only removes, it computes nothing.
 */
val MIGRATION_14_15 = object : Migration(14, 15) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `sessions_new` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `startTime` INTEGER NOT NULL,
                `endTime` INTEGER NOT NULL,
                `durationSeconds` INTEGER NOT NULL,
                `avgBpm` INTEGER NOT NULL,
                `maxBpm` INTEGER NOT NULL,
                `targetZone` INTEGER NOT NULL,
                `zone1Seconds` INTEGER NOT NULL,
                `zone2Seconds` INTEGER NOT NULL,
                `zone3Seconds` INTEGER NOT NULL,
                `zone4Seconds` INTEGER NOT NULL,
                `zone5Seconds` INTEGER NOT NULL,
                `runMode` TEXT NOT NULL,
                `distanceKm` REAL NOT NULL,
                `avgPaceMinPerKm` REAL NOT NULL,
                `noDataSeconds` INTEGER NOT NULL,
                `walkBreaksCount` INTEGER NOT NULL,
                `isRunWalkMode` INTEGER NOT NULL,
                `includeInAiTraining` INTEGER NOT NULL,
                `perceivedEffort` INTEGER,
                `sessionNote` TEXT,
                `startLatitude` REAL,
                `startLongitude` REAL,
                `weatherTempC` REAL,
                `weatherFeelsLikeC` REAL,
                `weatherHumidityPercent` INTEGER,
                `weatherWindSpeedKmh` REAL,
                `weatherConditionCode` INTEGER
            )
            """.trimIndent()
        )
        database.execSQL(
            """
            INSERT INTO `sessions_new` (
                id, startTime, endTime, durationSeconds, avgBpm, maxBpm, targetZone,
                zone1Seconds, zone2Seconds, zone3Seconds, zone4Seconds, zone5Seconds,
                runMode, distanceKm, avgPaceMinPerKm, noDataSeconds, walkBreaksCount,
                isRunWalkMode, includeInAiTraining, perceivedEffort, sessionNote,
                startLatitude, startLongitude, weatherTempC, weatherFeelsLikeC,
                weatherHumidityPercent, weatherWindSpeedKmh, weatherConditionCode
            )
            SELECT
                id, startTime, endTime, durationSeconds, avgBpm, maxBpm, targetZone,
                zone1Seconds, zone2Seconds, zone3Seconds, zone4Seconds, zone5Seconds,
                runMode, distanceKm, avgPaceMinPerKm, noDataSeconds, walkBreaksCount,
                isRunWalkMode, includeInAiTraining, perceivedEffort, sessionNote,
                startLatitude, startLongitude, weatherTempC, weatherFeelsLikeC,
                weatherHumidityPercent, weatherWindSpeedKmh, weatherConditionCode
            FROM `sessions`
            """.trimIndent()
        )
        database.execSQL("DROP TABLE `sessions`")
        database.execSQL("ALTER TABLE `sessions_new` RENAME TO `sessions`")
    }
}

/**
 * Records when each heart-rate sample was actually taken (#84).
 *
 * `elapsedSeconds` counts the Run's *running* seconds, so it stands still through a pause and can no
 * longer say what time a reading belongs to. Track points are stamped with the wall clock, so
 * without this column every point after the first pause — including every auto-pause at a crossing —
 * lines up against the wrong reading, or none at all.
 *
 * Nullable and not backfilled: for a run that was never paused, `startTime + elapsedSeconds` is the
 * same answer, and readers derive it that way when the column is null. Inventing a stored timestamp
 * for older paused runs would only record a guess as a fact.
 */
val MIGRATION_15_16 = object : Migration(15, 16) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE hr_samples ADD COLUMN timestampMillis INTEGER")
    }
}

/**
 * Records where a pause fell, on the fix that resumed the run (#84).
 *
 * Not nullable and not backfilled: false is the honest answer for every existing row. Where a pause
 * fell on an older run was never written down and cannot be recovered — those runs keep
 * the old behaviour, where only a gap longer than twenty seconds breaks the route.
 */
val MIGRATION_16_17 = object : Migration(16, 17) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE track_points ADD COLUMN startsAfterPause INTEGER NOT NULL DEFAULT 0")
    }
}

/**
 * Settles a version number that briefly meant two different things.
 *
 * A v17 was installed on the phone from an unmerged branch — the #163 pace work, which spends its
 * own v17 on `sessions.movingTimeSeconds` — before this branch spent v17 on `startsAfterPause`
 * above. Two databases now claim to be 17 and are not the same shape, and a version number is the
 * only thing Room has to tell them apart. Room also refuses to open a database carrying a column its
 * entities do not declare, so the phone cannot reach this branch by any ordinary path.
 *
 * Eighteen is the first number that means one thing again, and both shapes are brought to it by
 * asking the database what it actually has rather than trusting the number: the column #84 needs is
 * added if it is missing. A database that reached 17 the ordinary way — through [MIGRATION_16_17] —
 * finds nothing to do here.
 *
 * The other branch's column is left where it is. [MIGRATION_18_19] wants it anyway, and Room checks
 * the shape of the database only once every migration has run, so a column that is briefly early is
 * a column that is on time. Dropping and re-adding it would cost the moving times already stored on
 * that phone, and `ALTER TABLE ... DROP COLUMN` needs a SQLite newer than this app's minimum Android
 * carries.
 */
val MIGRATION_17_18 = object : Migration(17, 18) {
    override fun migrate(database: SupportSQLiteDatabase) {
        if (!database.hasColumn("track_points", "startsAfterPause")) {
            database.execSQL("ALTER TABLE track_points ADD COLUMN startsAfterPause INTEGER NOT NULL DEFAULT 0")
        }
    }
}

/** What the database says it has, rather than what its version number implies. */
private fun SupportSQLiteDatabase.hasColumn(table: String, column: String): Boolean =
    query("PRAGMA table_info(`$table`)").use { cursor ->
        val nameIndex = cursor.getColumnIndex("name")
        while (cursor.moveToNext()) {
            if (cursor.getString(nameIndex) == column) return true
        }
        false
    }

/**
 * Moving time (#163). Left null rather than computed here: working it out means measuring geodesic
 * distances between every pair of track points, which is Kotlin's job, not SQL's. A one-time pass
 * fills these in after the database opens — see [SessionRepository.backfillMovingTime].
 *
 * Added only if it is missing, because one phone already carries this column from the unmerged v17
 * described on [MIGRATION_17_18]; there it arrives with its moving times already measured, and the
 * backfill pass leaves a row that has an answer alone.
 */
val MIGRATION_18_19 = object : Migration(18, 19) {
    override fun migrate(database: SupportSQLiteDatabase) {
        if (!database.hasColumn("sessions", "movingTimeSeconds")) {
            database.execSQL("ALTER TABLE sessions ADD COLUMN movingTimeSeconds INTEGER")
        }
    }
}

/**
 * The record book (#49): the top three efforts at each record, one row per medal.
 *
 * Arrives empty, and fills as Runs finish. The history already recorded is not scored here — that
 * means measuring every stored track, which is Kotlin's job and a job of its own (#50) — so until
 * then the book only knows about Runs finished since the app was updated.
 */
val MIGRATION_19_20 = object : Migration(19, 20) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `achievements` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `sessionId` INTEGER NOT NULL,
                `type` TEXT NOT NULL,
                `medal` TEXT NOT NULL,
                `value` REAL NOT NULL,
                FOREIGN KEY(`sessionId`) REFERENCES `sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent()
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_achievements_sessionId` ON `achievements` (`sessionId`)"
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_achievements_type` ON `achievements` (`type`)"
        )
    }
}

/**
 * Effort (#61): what each Run cost, banked per Run.
 *
 * Every existing Run keeps a null, which is exactly the truth about them — nobody has scored them
 * yet — and is the state the history backfill (#62) looks for. Scoring them here is not an option
 * anyway: the score is weighted per second of `hr_samples` against the runner's zones, which is
 * Kotlin's arithmetic and not SQL's, the same division of labour [MIGRATION_18_19] makes.
 */
val MIGRATION_20_21 = object : Migration(20, 21) {
    override fun migrate(database: SupportSQLiteDatabase) {
        if (!database.hasColumn("sessions", "effortScore")) {
            database.execSQL("ALTER TABLE sessions ADD COLUMN effortScore INTEGER")
        }
    }
}

/**
 * The per-Run record of having been measured against the record book (#210).
 *
 * Every existing Run arrives unscored, and that is the repair rather than a side effect: a Run
 * whose scoring was missed before this shipped — the process killed on the way to the book, or the
 * write logged and lost — is invisible to everything that came before, because the rescue pass only
 * looks at Runs with no end time and the seeding pass declines once history is marked seeded. Left
 * unscored here, the first launch after the upgrade measures every Run once and the missing medals
 * appear. On a long history that is minutes of background arithmetic, once.
 *
 * Scoring them here is not an option: measuring a Run's best efforts means walking its stored track
 * point by point, which is Kotlin's arithmetic and not SQL's — the same division of labour
 * [MIGRATION_18_19] and [MIGRATION_20_21] make.
 */
val MIGRATION_21_22 = object : Migration(21, 22) {
    override fun migrate(database: SupportSQLiteDatabase) {
        if (!database.hasColumn("sessions", "recordsScored")) {
            database.execSQL("ALTER TABLE sessions ADD COLUMN recordsScored INTEGER NOT NULL DEFAULT 0")
        }
    }
}

/**
 * Every measured Run put back into the queue to be measured again, because the rule changed under
 * them (#165, [ADR 0012](docs/adr/0012-an-outage-is-a-leg-like-any-other.md)):
 * an Outage now carries its seconds the way it already carried its ground.
 *
 * No column is added or dropped. Nulling `movingTimeSeconds` is the whole of it, because null is
 * what [SessionRepository.backfillMovingTime] looks for, and re-measuring is the one thing that
 * makes a stored Run agree with its own Splits table — which is measured on read and so already
 * follows the new rule. Left alone, a Run holding an Outage would print one pace at the top of its
 * page and a faster set of them underneath.
 *
 * Outdoor and finished, matching the backfill's own query exactly: a treadmill Run has no track to
 * measure and a Run still being written measures itself when it ends. Costs one re-measure of the
 * whole history at the next launch, in the background, once.
 *
 * Until that pass reaches a Run, its pace is quoted against its own duration
 * ([RunnerSession.paceClockSeconds]) — the same "not measured yet" state history sat in before
 * the #163 backfill, and honest in a way that leaving the old answer in place would not be.
 */
val MIGRATION_22_23 = object : Migration(22, 23) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            "UPDATE sessions SET movingTimeSeconds = NULL WHERE endTime > 0 AND runMode = 'outdoor'"
        )
    }
}

/**
 * Room for the Reserve each Run is banded on (#228): [RunnerSession.bandedOnMaxHr] and
 * [RunnerSession.bandedOnRestingHr].
 *
 * Both nullable and both left null, which is the whole of the migration. The numbers these rows
 * would be filled with live in DataStore rather than in the database, so SQL cannot reach them —
 * but it does not need to, because null already reads as "banded against whatever history is
 * banded against" ([RunnerSession.bandedOnHrProfile]), and that is exactly the pair a backfill
 * would have written. A null here stays true until something moves the row: the one thing that
 * moves a finished Run onto another Reserve is the re-tally, and it stamps every row it re-bands.
 */
val MIGRATION_23_24 = object : Migration(23, 24) {
    override fun migrate(database: SupportSQLiteDatabase) {
        if (!database.hasColumn("sessions", "bandedOnMaxHr")) {
            database.execSQL("ALTER TABLE sessions ADD COLUMN bandedOnMaxHr INTEGER")
        }
        if (!database.hasColumn("sessions", "bandedOnRestingHr")) {
            database.execSQL("ALTER TABLE sessions ADD COLUMN bandedOnRestingHr INTEGER")
        }
    }
}

/**
 * Room for the Stage each Run was recorded under (#234): [RunnerSession.ranUnderStageId].
 *
 * Nullable and left null, which is the whole of the migration. The Stage a past Run was run under
 * was never written down anywhere, so there is nothing for SQL to recover it from — and the one
 * value a backfill could reach, the Stage the runner is on today, is precisely the assumption that
 * lets one Stage's work graduate the next. Null therefore means what it says: this Run answers no
 * Stage's requirement. History stops counting towards a graduation, and the Runs recorded from here
 * carry their own Stage and count towards theirs.
 */
val MIGRATION_24_25 = object : Migration(24, 25) {
    override fun migrate(database: SupportSQLiteDatabase) {
        if (!database.hasColumn("sessions", "ranUnderStageId")) {
            database.execSQL("ALTER TABLE sessions ADD COLUMN ranUnderStageId TEXT")
        }
    }
}

/**
 * Room for the Route library (#54): the `routes` table, and nothing else touched.
 *
 * A new table rather than a column, and one with no key into `sessions` either way — which is the
 * whole of why importing and deleting Routes can never cost a runner a Run. Every existing row of
 * every existing table is left exactly where it was.
 *
 * There is nothing to backfill. A Route is a course the runner keeps on purpose, and no earlier
 * version of the app recorded one; a phone upgrading to v26 has an empty library, which is the
 * truth about it. Turning past Runs into Routes is a thing the runner asks for one Run at a time
 * (#55), not something a migration should decide for them.
 */
val MIGRATION_25_26 = object : Migration(25, 26) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `routes` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`name` TEXT NOT NULL, " +
                "`distanceMeters` REAL NOT NULL, " +
                "`elevationGainMeters` REAL, " +
                "`polyline` TEXT NOT NULL, " +
                "`createdAtMillis` INTEGER NOT NULL, " +
                "`source` TEXT NOT NULL)"
        )
    }
}

/**
 * Room for the runner's Goals (#82): the `goals` table, and nothing else touched.
 *
 * A new table with no key into `sessions` either way, for the same reason the Route library has
 * none: setting or clearing a goal must never cost a Run, and deleting a Run must never quietly take
 * a goal with it. Every existing row of every existing table is left where it was.
 *
 * There is nothing to backfill. A goal is something the runner states, and no earlier version of the
 * app asked; a phone upgrading to v27 has no goals, which is the truth about it. Inventing one from
 * their recent weeks would be the app setting a target on the runner's behalf.
 *
 * The unique index over (period, metric) is the rule "one goal per period and metric" written where
 * it cannot be got round — the same rule the insert relies on to make stating a goal twice an edit
 * rather than a second goal.
 */
val MIGRATION_26_27 = object : Migration(26, 27) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `goals` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`period` TEXT NOT NULL, " +
                "`metric` TEXT NOT NULL, " +
                "`target` REAL NOT NULL, " +
                "`createdAtMillis` INTEGER NOT NULL)"
        )
        database.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_goals_period_metric` ON `goals` " +
                "(`period`, `metric`)"
        )
    }
}

/**
 * The table a treadmill Run's stated Best Efforts live in (#282).
 *
 * Nothing to backfill: before this there was no way to state one, so every existing Run starts with
 * none — which is exactly what an empty table says. History's records are untouched by the migration
 * and stay exactly as they were measured.
 *
 * The foreign key is the rule that a statement is part of its Run, so deleting the Run takes its
 * claims with it and no orphan can go on holding a medal. The unique index over (sessionId, type) is
 * "one statement per record distance per Run" written where it cannot be got round — the same rule
 * the insert relies on to make stating a time twice a correction rather than a second claim.
 */
val MIGRATION_27_28 = object : Migration(27, 28) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `stated_best_efforts` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`sessionId` INTEGER NOT NULL, " +
                "`type` TEXT NOT NULL, " +
                "`seconds` INTEGER NOT NULL, " +
                "FOREIGN KEY(`sessionId`) REFERENCES `sessions`(`id`) " +
                "ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        database.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_stated_best_efforts_sessionId_type` " +
                "ON `stated_best_efforts` (`sessionId`, `type`)"
        )
    }
}

/**
 * Adds the Walk mark (#275) — see [RunnerSession.isWalk].
 *
 * Every Run already in history stays a Run, which is the column's default and the whole of the
 * upgrade: nothing in a stored Run distinguishes a walk from a run, so an app that guessed would
 * rewrite Fitness, Fatigue and Form on days the runner never asked it to touch. Retagging is the
 * runner's to do, one Run at a time, and the same rule covers an older archive restored on top.
 */
val MIGRATION_28_29 = object : Migration(28, 29) {
    override fun migrate(database: SupportSQLiteDatabase) {
        if (!database.hasColumn("sessions", "isWalk")) {
            database.execSQL("ALTER TABLE sessions ADD COLUMN isWalk INTEGER NOT NULL DEFAULT 0")
        }
    }
}

/**
 * Room for the Workout each Run followed (#292): [RunnerSession.ranUnderWorkoutId].
 *
 * Nullable and left null, for the reason [MIGRATION_24_25] leaves the Stage null: no earlier
 * version wrote a Run's Workout down, so there is nothing for SQL to recover it from, and the one
 * value a backfill could reach is a guess. Here the guess would be the expensive kind — a past Run
 * wrongly called a Test would silence the three-week prompt for three weeks — so history simply
 * holds no Test, and the first Test the runner runs from here starts the clock.
 */
val MIGRATION_29_30 = object : Migration(29, 30) {
    override fun migrate(database: SupportSQLiteDatabase) {
        if (!database.hasColumn("sessions", "ranUnderWorkoutId")) {
            database.execSQL("ALTER TABLE sessions ADD COLUMN ranUnderWorkoutId TEXT")
        }
    }
}

/**
 * Room for whether a Run's Stage has been settled (#297): [RunnerSession.stageSettled].
 *
 * **Every Run already in history arrives settled**, which is the opposite of what [MIGRATION_21_22]
 * does with the record book's mark and for the opposite reason. There, an unscored history was the
 * repair. Here, the settlement *grants a Stage* — and the graduation rule is forwards-only
 * ([ADR 0016](docs/adr/0016-a-requirement-stated-in-numbers-is-not-the-coachs-to-judge.md)): a
 * launch that walked every Run ever recorded and put each to the rule is precisely the pass over
 * history the rule refuses to make, and it would land as the runner being jumped two Stages by an
 * upgrade. So the column is added as a debt and every existing row is paid off in the same breath,
 * leaving the pass with only the Runs recorded from here.
 *
 * The same is true of an older archive restored on top: its rows come back settled, and a Run
 * restored from a backup has already had whatever settlement it was going to get.
 */
val MIGRATION_30_31 = object : Migration(30, 31) {
    override fun migrate(database: SupportSQLiteDatabase) {
        if (!database.hasColumn("sessions", "stageSettled")) {
            database.execSQL("ALTER TABLE sessions ADD COLUMN stageSettled INTEGER NOT NULL DEFAULT 0")
        }
        database.execSQL("UPDATE sessions SET stageSettled = 1")
    }
}

/**
 * Room for the offset a Run was recorded at (#304): [RunnerSession.ranAtUtcOffsetSeconds].
 *
 * Left null on every Run already in history, which is neither a repair nor a debt but the plain
 * truth: those Runs never wrote down where the runner's clock was, and nothing can work it out
 * afterwards. The only offset this could fill them with is the one the phone is on the day of the
 * upgrade, and a runner who upgrades abroad would have their whole history re-dated to where they
 * are standing — the exact fault the column exists to stop, applied to every Run at once. They keep
 * being read in the phone's current zone, as they always have been.
 *
 * An older archive restored on top comes back the same way, and for the same reason.
 */
val MIGRATION_31_32 = object : Migration(31, 32) {
    override fun migrate(database: SupportSQLiteDatabase) {
        if (!database.hasColumn("sessions", "ranAtUtcOffsetSeconds")) {
            database.execSQL("ALTER TABLE sessions ADD COLUMN ranAtUtcOffsetSeconds INTEGER")
        }
    }
}

/**
 * Room for the Pauses of a Run (#328): [RunPause].
 *
 * Empty for every Run already in history, and nothing could fill it. A Pause left one mark and only
 * on an outdoor Run — the bit on the fix that resumed it — and the instants that mark stands between
 * are the fixes either side, not the Run's own boundaries. Backfilling from it would write down
 * approximations as though they had been measured, and would still leave every treadmill Run empty,
 * which is the case this table exists for. Those Runs keep being read the only way they can be: an
 * Export falls back to the mark on the track, and a Run with neither states how long its Pauses were
 * between its two clocks, as it always has.
 */
val MIGRATION_32_33 = object : Migration(32, 33) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `run_pauses` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `sessionId` INTEGER NOT NULL,
                `startTimeMillis` INTEGER NOT NULL,
                `endTimeMillis` INTEGER NOT NULL,
                FOREIGN KEY(`sessionId`) REFERENCES `sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent()
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_run_pauses_sessionId` ON `run_pauses` (`sessionId`)"
        )
    }
}

/**
 * The table of named places the runner keeps (#69).
 *
 * Empty on arrival and nothing could fill it. A Segment is the runner saying "this stretch is a
 * thing to me", and no pass over history could work out which stretches those are — the whole of
 * what makes one is a decision nobody has made yet.
 *
 * `sourceSessionId` is nullable and set null rather than cascaded, which is the point of the row:
 * see [Segment]. Deleting the Run a place was traced from forgets where it came from, not the place.
 */
val MIGRATION_33_34 = object : Migration(33, 34) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `segments` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `name` TEXT NOT NULL,
                `polyline` TEXT NOT NULL,
                `distanceMeters` REAL NOT NULL,
                `sourceSessionId` INTEGER,
                `createdAtMillis` INTEGER NOT NULL,
                FOREIGN KEY(`sourceSessionId`) REFERENCES `sessions`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL
            )
            """.trimIndent()
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_segments_sourceSessionId` ON `segments` (`sourceSessionId`)"
        )
    }
}

/**
 * The table of times run at the runner's named places, and the two debts that keep it filled (#70).
 *
 * Empty on arrival, and unlike the Segments table it hangs off, something *can* fill it: creating a
 * Segment walks all of history against it, and every Run that finishes afterwards is walked against
 * every Segment ([com.example.runningapp.segments.SegmentTiming]). A runner upgrading into this
 * therefore arrives at Segments cut under v34 that nothing has ever been timed against, which is
 * what `segments.historyTimed` is for: every one of them owes history a walk, and the launch pass
 * pays it.
 *
 * Cascaded from both parents, which is the whole shape of the row: an effort is a time at a place,
 * run on a Run, and it means nothing once either of those is gone. See [SegmentEffort].
 */
val MIGRATION_34_35 = object : Migration(34, 35) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `segment_efforts` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `segmentId` INTEGER NOT NULL,
                `sessionId` INTEGER NOT NULL,
                `startedAtMillis` INTEGER NOT NULL,
                `finishedAtMillis` INTEGER NOT NULL,
                FOREIGN KEY(`segmentId`) REFERENCES `segments`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                FOREIGN KEY(`sessionId`) REFERENCES `sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent()
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_segment_efforts_segmentId` ON `segment_efforts` (`segmentId`)"
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_segment_efforts_sessionId` ON `segment_efforts` (`sessionId`)"
        )
        database.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS " +
                "`index_segment_efforts_segmentId_sessionId_startedAtMillis` " +
                "ON `segment_efforts` (`segmentId`, `sessionId`, `startedAtMillis`)"
        )

        // The two debts that keep the table filled across a process that dies, and the one asymmetry
        // between them. Every Segment owes history a walk, including the ones cut under v34 before
        // there was any such thing as an effort — that is what gets them their efforts at all. No
        // Run owes anything, because those same Segment-side walks cover every Run there is, and a
        // Run-side debt on all of history would walk the whole thing twice on one launch.
        database.execSQL("ALTER TABLE `segments` ADD COLUMN `historyTimed` INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE `sessions` ADD COLUMN `segmentsTimed` INTEGER NOT NULL DEFAULT 0")
        database.execSQL("UPDATE `sessions` SET `segmentsTimed` = 1")
    }
}

/**
 * The shapes Runs are matched to each other by (#73).
 *
 * No debt column beside it, unlike v35: the table's own emptiness is the debt. Every Run in history
 * is therefore owed a shape on the first launch after this, which is the backfill the matching needs
 * — a runner's fourteenth lap of the park must be able to say so on the day this ships, and nothing
 * else could ever reach back over a history nobody was tagging as they ran it.
 */
val MIGRATION_35_36 = object : Migration(35, 36) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `run_shapes` (
                `sessionId` INTEGER PRIMARY KEY NOT NULL,
                `shape` TEXT,
                `distanceMeters` REAL NOT NULL,
                FOREIGN KEY(`sessionId`) REFERENCES `sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent()
        )
    }
}


/**
 * Every Run's claim at every Record, banked rather than only the top three (#75).
 *
 * The Records section shows the all-time top ten at each Record and charts how the runner's times
 * there have moved, and neither can be read off a book three deep. So the same measurement is stored
 * deeper — see [RunEffortRow], which argues why that is one measurement stored twice and not two
 * measurements.
 *
 * **Every finished Run is handed back its scoring**, which is what fills the new table for history.
 * The debt column is the one #210 already put there ([RunnerSession.recordsScored]), and this is the
 * second time a migration has cleared it wholesale — v21 to v22 was the first. Paying it means
 * measuring every stored track again, which is minutes of background work at one launch, resumable a
 * Run at a time.
 *
 * **The book comes out of that pass as it went in.** `standingsAfter` drops a Run's own rows before
 * ranking it and puts the same effort back at the same number, so re-scoring a Run against a book it
 * is already in changes nothing about the book — the pass exists to fill the rows underneath it. The
 * one thing it does move is a tie the incremental path had settled the other way round from a
 * rebuild, which it settles the same way for good (see
 * [com.example.runningapp.analysis.standingsAfter]).
 *
 * A table left to fill itself would not do here, the way v36's `run_shapes` could. There, an absent
 * row is a Run nobody has measured; here, an absent row is also what a Walk and an unfinished Run
 * correctly hold, so emptiness could never be read as a debt.
 *
 * **And the fill itself is written down**, in `record_fill` beside the new table (see
 * [RecordFillRow]). Clearing the marks is what makes the whole of history owe a re-measuring; the
 * flag is that debt said out loud, so the Records section can cover itself up for exactly as long
 * as `run_efforts` holds a slice rather than the whole. It has to be raised here, in SQL, because
 * this is the moment the fill begins and a migration cannot reach DataStore to say so — and it has
 * to be a durable fact rather than something counted afterwards, because a backfill of one Run and
 * an ordinary Tuesday's Run awaiting its own scoring are the same count and must not be the same
 * answer.
 *
 * [MIGRATION_21_22] cleared the same column across the same history and raises nothing, which is
 * not an oversight: `run_efforts` did not exist at v22, so there was no fill to be part-way
 * through, and every upgrade that passes through it also passes through here, where the debt is
 * raised over the whole of history anyway. A restored archive is covered from the same direction —
 * an archive older than v37 arrives through this migration and has the debt raised over its
 * history, and one at v37 or later brings `record_fill` with it, so a backup taken mid-fill is
 * restored still owing that fill. The seeding pass a restore sets off
 * ([SessionRepository.seedRecordsFromHistory]) writes the whole table in one transaction and so
 * never shows a slice of its own.
 */
val MIGRATION_36_37 = object : Migration(36, 37) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `run_efforts` (
                `sessionId` INTEGER NOT NULL,
                `type` TEXT NOT NULL,
                `value` REAL NOT NULL,
                PRIMARY KEY(`sessionId`, `type`),
                FOREIGN KEY(`sessionId`) REFERENCES `sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent()
        )
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_run_efforts_type` ON `run_efforts` (`type`)")
        database.execSQL("UPDATE `sessions` SET `recordsScored` = 0")
        // And the debt those cleared marks add up to, written down as the one fact it is
        // ([RecordFillRow]): from here until the launch pass has been through the whole of history,
        // `run_efforts` holds a slice of it, and the Records section must say so rather than call
        // the first Run it measured an all-time best. Two statements and no per-Run work, so the
        // migration stays as cheap as it was.
        database.execSQL(RECORD_FILL_TABLE_SQL)
        database.execSQL(RAISE_WHOLESALE_FILL_SQL)
    }
}

/**
 * Where a Run's AI summary is kept (#76) — see [RunSummaryRow].
 *
 * A table and nothing else. There is no backfill and no debt to raise, which is what separates this
 * from [MIGRATION_36_37] next door: a summary is written the first time its Run is *opened*, so an
 * empty table is the correct and complete description of a history nobody has browsed yet. Filling
 * it for history would be exactly the thing the feature refuses to do — send every Run the runner
 * has ever done to a model, most of which they will never look at again.
 */
val MIGRATION_37_38 = object : Migration(37, 38) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `run_summaries` (
                `sessionId` INTEGER PRIMARY KEY NOT NULL,
                `text` TEXT NOT NULL,
                `writtenAtMillis` INTEGER NOT NULL,
                FOREIGN KEY(`sessionId`) REFERENCES `sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent()
        )
    }
}

/**
 * Room for the course a Run set out to follow (#56): [RunnerSession.ranAlongRouteId] and the
 * direction beside it.
 *
 * Two columns and nothing else. Every Run already in history follows no course, which is not the
 * migration giving up on them but the only true thing that can be said: the app had no way to be
 * told a course before this, so no Run in history was ever started on one. A backfill matching old
 * Runs to Routes by their shape would be writing down a guess — a Run that happens to cross a
 * course's ground is not a Run that set out to follow it — and the whole reason this is stamped at
 * START is that intent cannot be recovered afterwards.
 */
val MIGRATION_38_39 = object : Migration(38, 39) {
    override fun migrate(database: SupportSQLiteDatabase) {
        if (!database.hasColumn("sessions", "ranAlongRouteId")) {
            database.execSQL("ALTER TABLE sessions ADD COLUMN ranAlongRouteId INTEGER")
        }
        if (!database.hasColumn("sessions", "ranAlongRouteReversed")) {
            database.execSQL(
                "ALTER TABLE sessions ADD COLUMN ranAlongRouteReversed INTEGER NOT NULL DEFAULT 0"
            )
        }
    }
}

/**
 * Where a Run that owes its Walk mark is written down (#371) — see [WalkMarkDebtRow].
 *
 * A table and nothing else. There is no backfill and nothing to raise over history, which is what
 * separates this from [MIGRATION_36_37]: a debt here is raised by one settlement at the moment it
 * judges a Run on a word the row disagrees with, and no such moment can be recovered afterwards. A
 * Run already settled with an unmarked row is unreachable — the settlement is spent and the word it
 * carried died with its process — so an empty table is the honest description of every history that
 * arrives here, and the runner's own tick is the only remedy those Runs ever had.
 */
val MIGRATION_39_40 = object : Migration(39, 40) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(WALK_MARK_DEBTS_TABLE_SQL)
    }
}

/**
 * Where a launch pass that owes history a re-measuring is written down (#349) — see
 * [HistoryDebtRow].
 *
 * A table **and** a backfill, which is what separates this from [MIGRATION_39_40] and puts it beside
 * [MIGRATION_36_37]: the two passes this is for have been rewriting Runs' numbers since #163 and #62
 * shipped, with nothing anywhere saying so, and the upgrade is the one moment that can honestly
 * raise the debt — before a line of Kotlin runs, so no reader can see a clean history first. What is
 * raised here is what a Run Summary covers itself with for the whole of the first launch after the
 * upgrade, and no longer: each pass lowers its own debt when it has been through its list.
 *
 * Nothing is raised on an install whose history is already measured, which is most of them.
 */
val MIGRATION_40_41 = object : Migration(40, 41) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(HISTORY_DEBTS_TABLE_SQL)
        database.execSQL(RAISE_MOVING_TIME_DEBT_SQL)
        database.execSQL(RAISE_EFFORT_SCORE_DEBT_SQL)
    }
}

/**
 * The library as the upgrade at #399 finds it, in the order that decides which row of a collision
 * survives — see [com.example.runningapp.routes.libraryRedrawn].
 *
 * The name, the source and `createdAtMillis` are not read because the pass never moves them.
 */
const val READ_LIBRARY_AS_KEPT_SQL =
    "SELECT id, distanceMeters, elevationGainMeters, length(polyline) FROM routes ORDER BY id"

/**
 * How much of a Route's line is carried back from the database at a time (#399).
 *
 * A cursor hands a row over through a window of a couple of megabytes, and it is the *value* that
 * has to fit in it, not the app's memory. A line kept before #354 holds every point its file held,
 * unthinned, and a file may hold two hundred thousand of them
 * (`MOST_POINTS_A_ROUTE_MAY_HAVE` in [com.example.runningapp.routes.GpxRouteReader]) — twenty-odd
 * characters each, so four megabytes of text in one column. Asking a cursor for that whole value
 * throws, and thrown here it is thrown inside the upgrade, which then rolls back and is tried again
 * at the next launch: an app that will not open, for the one runner whose library holds the very row
 * this pass exists to thin.
 *
 * So the line is fetched a piece at a time and joined here. A hundred thousand characters is far
 * under the window and few enough pieces that the longest line a reader will accept costs a handful
 * of queries.
 */
private const val MOST_CHARACTERS_OF_A_LINE_READ_AT_ONCE = 100_000

/**
 * One piece of one Route's line, by character (#399).
 *
 * `substr` counts characters rather than bytes on a text value, which is what `length` above counts
 * too, so the two agree about where a line ends — see [MOST_CHARACTERS_OF_A_LINE_READ_AT_ONCE] for
 * why the line is not simply read whole.
 */
const val READ_ROUTE_LINE_PIECE_SQL = "SELECT substr(polyline, ?, ?) FROM routes WHERE id = ?"

/**
 * A past Run sent to the Route that survived a merge (#399).
 *
 * `sessions.ranAlongRouteId` is the one place outside the `routes` table where a Route's id is
 * durably held (#56), and it is read to draw the course beside a Run that followed it
 * ([SessionRepository.routeLineForRunFlow]). Left alone, a Run that followed the losing row would
 * point at a row that is gone and its page would draw no course — so it is pointed at the row that
 * holds that very same line instead, which is the course it actually ran.
 *
 * Run before the row is dropped, and in the same transaction as the drop, because between the two
 * the Run would be pointing at nothing.
 */
const val REDIRECT_RAN_ALONG_MERGED_ROUTE_SQL =
    "UPDATE sessions SET ranAlongRouteId = ? WHERE ranAlongRouteId = ?"

/** The losing row of a merged pair, once every Run following it has been sent to the winner. */
const val DROP_MERGED_ROUTE_SQL = "DELETE FROM routes WHERE id = ?"

/**
 * A climb handed to the survivor of a merge by the row it absorbed (#355, #403).
 *
 * On its own rather than folded into [REDRAW_ROUTE_SQL] because the survivor was decided, and
 * written, before the row that hands it a climb was even read — and a survivor whose line and
 * distance were already right is never redrawn at all, so for that row this is the only write there
 * is. Only the climb is in the `SET`: the line and the distance of the surviving row are settled
 * and this must not disturb them.
 */
const val BANK_MERGED_ROUTE_CLIMB_SQL =
    "UPDATE routes SET elevationGainMeters = ? WHERE id = ?"

/**
 * One row's line and numbers rewritten where it stands (#399).
 *
 * The name and `createdAtMillis` are deliberately not in the `SET`: the name is the runner's, and
 * when they kept the course is a fact about their library rather than about the rule that draws it.
 */
const val REDRAW_ROUTE_SQL =
    "UPDATE routes SET polyline = ?, distanceMeters = ?, elevationGainMeters = ? WHERE id = ?"

/**
 * The Route library redrawn by #354's rule, so the library has one identity rule and not two (#399).
 *
 * #354 made both doors into the library draw a Route's line the one way, and rows kept before it
 * were not written that way — an imported row holds every point its file held, unthinned. A Route's
 * identity is the exact text of its line, so handing the app a file it had already imported would
 * find nothing to re-measure and keep a second row under the same name (#304): the very fault #354
 * closed, arriving by the upgrade instead of by the two doors.
 *
 * **A backfill and nothing else** — no table, no column. What is written is decided entirely by
 * [com.example.runningapp.routes.libraryRedrawn], which is pure Kotlin and where every decision the
 * pass makes is argued and tested; all that happens here is a read, a call, and the writes. It has
 * to be Kotlin rather than SQL because redrawing a line means running the very thinning both doors
 * run, and a rule written a second time in SQL is a rule that will eventually be changed once.
 *
 * A library that never held a Route — most of them — reads no rows and writes nothing.
 *
 * The lines are carried back in pieces rather than asked for whole
 * ([MOST_CHARACTERS_OF_A_LINE_READ_AT_ONCE]): the one row this pass most needs to reach — a big
 * pre-#354 import, every point of its file still in it — is exactly the row a cursor cannot hand
 * over in one value. Thinning it here is also what makes it readable by everything else afterwards.
 *
 * It runs before the first read of the upgraded file, so what it costs is a delay to that read. The
 * thinning is what costs, and it is bounded on both axes: a library holds a handful of courses, and
 * each is thinned from a bounded number of places
 * (`MOST_POINTS_A_COURSE_IS_THINNED_FROM` in [com.example.runningapp.routes.courseOf]), however many
 * its file once held. That bound is why the pass can be a redraw of everything rather than a debt written
 * down and worked off later ([HistoryDebtRow]) — there is no history here, only the library.
 *
 * Nothing outside the database holds a Route's id: the course picked for the next Run lives in
 * Compose's saved state and is looked up by id against the library each time it is drawn
 * (`MainActivity`), so a picked row that is gone shows as no course picked rather than as a Run set
 * out on a course that does not exist. The one durable holder is `sessions.ranAlongRouteId`, and it
 * is rewritten here ([REDIRECT_RAN_ALONG_MERGED_ROUTE_SQL]).
 */
/**
 * One row of `routes` as the upgrade first sees it: everything about it except its line (#399).
 *
 * The line is the one thing that can be big, so it is not read with the rest — how long it is comes
 * back instead, and the line itself is fetched when the pass reaches that row ([lineOfRoute]).
 */
private data class RouteAsFound(
    val id: Long,
    val distanceMeters: Double,
    val elevationGainMeters: Double?,
    val lineCharacters: Long,
)

/**
 * One Route's line, carried back a piece at a time (#399).
 *
 * The pieces are joined in the order they were taken, so what comes back is the column's own text —
 * [MOST_CHARACTERS_OF_A_LINE_READ_AT_ONCE] says why it may not simply be asked for at once. A line
 * of no characters is no line, and asks for nothing.
 */
private fun lineOfRoute(database: SupportSQLiteDatabase, id: Long, characters: Long): String {
    if (characters <= 0L) return ""
    val line = StringBuilder(characters.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    var from = 1L
    while (from <= characters) {
        database.query(
            READ_ROUTE_LINE_PIECE_SQL,
            arrayOf<Any?>(from, MOST_CHARACTERS_OF_A_LINE_READ_AT_ONCE, id),
        ).use { piece ->
            if (piece.moveToFirst() && !piece.isNull(0)) line.append(piece.getString(0))
        }
        from += MOST_CHARACTERS_OF_A_LINE_READ_AT_ONCE
    }
    return line.toString()
}

val MIGRATION_41_42 = object : Migration(41, 42) {
    override fun migrate(database: SupportSQLiteDatabase) {
        // The library without its lines: four small numbers a row, in the order that decides which
        // row of a collision survives. The lines are fetched below, one at a time.
        val rowsAsFound = ArrayList<RouteAsFound>()
        database.query(READ_LIBRARY_AS_KEPT_SQL).use { row ->
            while (row.moveToNext()) {
                rowsAsFound += RouteAsFound(
                    id = row.getLong(0),
                    distanceMeters = row.getDouble(1),
                    elevationGainMeters = if (row.isNull(2)) null else row.getDouble(2),
                    lineCharacters = row.getLong(3),
                )
            }
        }
        if (rowsAsFound.isEmpty()) return

        // Lazily on both sides — one stored line fetched at a time, and one redrawn line written at
        // a time. That is the rule stated at [libraryRedrawn], and it is why the writing is a walk
        // over a sequence rather than a walk over lists the pass has finished building.
        //
        // The steps arrive in the order they must be carried out, which is not "every merge, then
        // every redraw": a row is redrawn as it is reached, so a later row can still redraw onto the
        // line a losing row is holding at that moment. Nothing sees it. The whole pass is one
        // transaction, and the column deliberately carries no unique constraint
        // ([com.example.runningapp.data.RouteDao.keepRoute]) — so a moment where two rows share a
        // line is a moment inside a write that has not landed yet.
        val steps = libraryRedrawn(
            rowsAsFound.asSequence().map { found ->
                RouteAsKept(
                    id = found.id,
                    distanceMeters = found.distanceMeters,
                    elevationGainMeters = found.elevationGainMeters,
                    // In pieces, never whole: see [MOST_CHARACTERS_OF_A_LINE_READ_AT_ONCE].
                    polyline = lineOfRoute(database, id = found.id, characters = found.lineCharacters),
                )
            }
        )
        for (step in steps) {
            when (step) {
                is RouteRedrawn -> database.execSQL(
                    REDRAW_ROUTE_SQL,
                    arrayOf(
                        step.polyline,
                        step.distanceMeters,
                        step.elevationGainMeters,
                        step.id,
                    ),
                )

                is RouteMerged -> {
                    // The redirect first and in the same transaction as the drop, because between
                    // the two a Run would be pointing at nothing.
                    database.execSQL(
                        REDIRECT_RAN_ALONG_MERGED_ROUTE_SQL,
                        arrayOf<Any?>(step.keptId, step.lostId),
                    )
                    database.execSQL(DROP_MERGED_ROUTE_SQL, arrayOf<Any?>(step.lostId))
                }

                is RouteClimbBanked -> database.execSQL(
                    BANK_MERGED_ROUTE_CLIMB_SQL,
                    arrayOf<Any?>(step.elevationGainMeters, step.id),
                )
            }
        }
    }
}

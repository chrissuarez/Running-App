# Running snapshot contract (format version 1)

The machine-readable description of the snapshot the Running app serves to the Gym app on the
phone. Spec: [#15](https://github.com/chrissuarez/stronger/issues/15). This folder is the
**master copy**. The Running app keeps a copy and checks it against this one.

## Files

- `running-snapshot.schema.json`: JSON Schema (draft 2020-12). The root accepts the full-history
  export; `$defs/Snapshot180Days` adds the 180-day rule.
- `examples/`: `normal`, `empty-history`, `run-without-effort-score`, `newer-version`.
- `SHA256SUMS`: SHA-256 of the schema and each example, `sha256sum` format, paths relative to this folder.

## The shape

```
RunningSnapshot {
  formatVersion: 1
  generatedAt:   instant, UTC, ends in Z
  fatigue: [ { date: yyyy-MM-dd (the phone's time zone), value: number } ]  // oldest first, no gaps
  runs:    [ { runId: UUID, endTime: instant (UTC), effortScore: number | null, walk: boolean,
             durationSeconds?: number | null } ]
}
```

- Two variants. The **180-day snapshot** (what the Gym app reads) has exactly 180 `fatigue`
  entries, one per day, the last one being today. The **full-history export** (the one-off
  file for the laptop backtest, never committed) has one entry per day for every day, at least one.
  Everything else is identical.
- Days with no Run still have a Fatigue entry. `runs` has only non-deleted Runs that ended in the
  same window, oldest first. "Empty history" is 180 Fatigue entries and no Runs.
- `effortScore` is `null` when the Run has no heart rate, never `0`.
- `durationSeconds` (optional, additive: no version bump) is the Run's length in seconds as the Running app
  shows it; `null` or absent when unknown. A session under 600 seconds (10 minutes) is not a Run: the Running
  app leaves it out, and the Gym app ignores it too. A Run with no `durationSeconds` still counts.
- `runId` is the Run's permanent UUID, never the internal auto-increment ID.
- A schema cannot say "the days are consecutive" or "the last day is today", so the validator
  checks consecutive days, oldest first, and that each timestamp is a real instant. "Ending today" is the Running app's own test.

## Version rules

- **Bump `formatVersion`** on any change an older reader would misread: a field removed, renamed
  or given a new meaning, or the window shortened.
- **Do not bump** for a purely additive field. Add it to the schema and the examples.
- **Readers ignore unknown fields.** The schema allows extra properties.
- A reader that receives a `formatVersion` **newer** than it knows treats the read as failed
  (and falls back to its last copy). It is not a corrupt payload: the validator answers `Newer`,
  not `Invalid`, and does not check the rest of the payload, which may have a different shape.
- The Running app serves the newest version it knows.
- A bump adds a new schema file for the new version, keeps the old one, and updates the examples.

## Validator (JVM)

Module `:running-contract` (plain Kotlin/JVM, no Android):

```kotlin
RunningSnapshotContract.check(json)                          // 180-day snapshot
RunningSnapshotContract.check(json, Variant.FullHistory)     // the backtest export
// -> SnapshotCheck.Valid(formatVersion) | Newer(formatVersion) | Invalid(errors)
```

Test: `./gradlew :running-contract:test`.

## How the Running app keeps its copy (drift test)

1. The Running app commits a copy of `running-snapshot.schema.json`, the four examples and
   `SHA256SUMS` under its test resources (for example `app/src/test/resources/stronger-contract/`).
   It validates its own snapshot builder's output against that copy.
2. Its drift test hashes each copied file with SHA-256 and compares the digests to this
   folder's `SHA256SUMS`, fetched from the master at
   `https://raw.githubusercontent.com/chrissuarez/stronger/spec/gym-app-v1/running-contract/src/main/resources/stronger/runningcontract/SHA256SUMS`
   (the branch the Running app is pinned to). A mismatch fails the test and says which file differs.
3. When this master changes, the Running app copies the new files in, in one commit. Until it
   does, its drift test is red on purpose.
4. Here, `RunningSnapshotContractTest` fails if `SHA256SUMS` does not match the files, so the
   master's checksums cannot go stale. After editing a file, run `sha256sum running-snapshot.schema.json examples/*.json > SHA256SUMS` in this folder.
5. Hash the bytes as stored (LF line endings, UTF-8); do not re-serialise the JSON.

# Running App

An Android heart-rate coach: a Bluetooth chest strap feeds a live run, the app
coaches the runner through it by voice, and records it. This glossary fixes the
words the code and the issues should use for that.

## Language

**Run ID**:
A Run's permanent UUID, the name the Gym app and the hub know it by (#562). Random for a
new Run; for a Run kept before Run IDs existed, a name-based UUID from its start time, given
once by the upgrade, so a restored pre-upgrade Archive gets the same Run IDs. The
auto-increment row id stays the app's own key. Paired with **last-changed**, the time
anything sent outward about the Run last moved.
_Avoid_: session id (that is the internal row id)

**Tombstone**:
What a deleted Run leaves: its Run ID, the delete's time and its last contents, in a table
of its own (#562). The Run's row still goes, so nothing that reads history has to skip it.

**Run**:
One recorded outing, from the moment the runner presses START until it is
stopped or auto-stops. A live thing before it is a saved one: it holds the
clock, the Phase it is in, and everything counted so far. A Run can also end
without being stopped — the system taking the service out from under it while it
was still recording — and that is not a way for a Run to disappear: it is
finished there and then from the seconds it had already written down, and the
runner is told it happened (#309). The one exception is a Run that never
recorded a second, torn down in the instant between START and its row landing:
there is nothing to finish it from and nothing to show, so its empty row is
taken away rather than left on disk as a Run nobody can ever see (#314). A Run
the runner stopped inside that same instant is no loss at all — its own totals
are banked and waiting only for the row number to address them to, so the
teardown hands them over and the Run is in history with the totals it ran,
told to nobody because nothing was taken from anybody (#361).
_Avoid_: session, activity — except inside the FIT Export, where `session` and
`activity` are the format's own names for its messages, exactly as `lap` is (see
**Split**). `FitActivity`, `RunFitActivity`, `SessionMesg` and `ActivityMesg` name
what is in the file; everything on this side of that boundary is still a Run.

**Plan**:
The whole schedule a runner is following: an ordered list of Stages, fixed in
the app rather than built by anyone.
_Avoid_: program, schedule

**Stage**:
One block of a Plan, holding the Workouts available in it and the requirement
for leaving it. A runner is in exactly one Stage at a time. Every Run writes
down the Stage it was run under, fixed when START is pressed, and a Stage's
requirement is answered only by the Runs recorded under that Stage — so one
Stage's work can never graduate the next, and a Run carrying no Stage answers
nothing (#234). A Stage later in the Plan than the one the runner is in is
locked, and shown as such; the Stage they are in never is, and neither is one
they have left. That is worked out from where they stand rather than declared on
the Stage, so a graduation clears the padlock by itself (#301).
_Avoid_: phase (a Phase is a stretch of a single Run), level, block

**Stage Requirement**:
What a Stage asks for before it will be let go of. Always written in prose for
the runner to read, and sometimes also in numbers — a Best Effort at a record
distance, in a time. Where it is written in numbers the app measures it and
decides it, and the coach is fenced out of it entirely; where it holds a
judgement, such as "4 weeks of consistent Zone 2 training", the **Graduation
Judge** decides
([ADR 0016](docs/adr/0016-a-requirement-stated-in-numbers-is-not-the-coachs-to-judge.md),
[ADR 0023](docs/adr/0023-the-graduation-is-a-typed-judgement-the-debrief-is-prose.md)).
A requirement written in numbers is answered by any finished Run that is not a
Walk, whichever kind of session it was — an Open Run included, because a time is
a time wherever it turned up. It is asked once the runner can no longer change
what the Run was: when the "How did that feel?" sheet closes, or straight away
for a Run no sheet was shown for, or at the next launch for a sheet nobody ever
answered. Never at STOP, because the Walk mark has not been given yet (#297).
Granted forwards only, never from a pass over
history, and never taken back by the app (#290). The runner may take one back
themselves — see **Moving Back a Stage**. Where history already holds a Run that
would clear the bar, the Stage card names it and says a new one would count —
a statement of what happened, never an offer, and nothing changes when it
appears (#293). On the last Stage of a Plan, answering it records a Plan
Completion rather than moving the runner anywhere (#294).
_Avoid_: graduation criteria, goal (a Goal is the runner's own distance or time
target), unlock condition

**Stage Training Record**:
What the app has recorded under the Stage the runner is in, counted week by week
and handed to the coach as a fact (#289). Only qualifying Runs are in it: a
structured Run recorded under that Stage that the runner did not mark a Walk and
did not keep from the coach — the same Runs a graduation may rest on. The same
test picks which of the three Runs the coach is shown are put to the Graduation
Judge. A
week nobody ran in is a week counted as nought, because an empty week is the
half of "consistent" a total cannot say. It exists because the coach is shown
only the Stage's last three sessions of any kind, so a requirement written in
weeks was judged through a keyhole barely a week wide — and told a runner three
weeks into a block that it was only just beginning. How long the training has
run is measured in whole seven-day weeks gone by since the first qualifying Run, never
in the number of Monday-starting rows: a Sunday start puts four rows on the list
a fortnight in, and nothing in the app takes a graduation back. The app counts; whether
the count is *consistent* stays the Graduation Judge's
([ADR 0019](docs/adr/0019-the-app-counts-the-training-the-coach-judges-the-consistency.md)).
The judge's copy also carries each week's seconds in every heart-rate zone, so a
requirement written as a zone is judged on where the weeks' time was spent; the
coach's copy carries the count only
([ADR 0025](docs/adr/0025-the-judges-record-carries-where-each-weeks-heart-rate-was.md)).
_Avoid_: training history (the whole record book, across every Stage), streak,
weekly volume (the bars on the Progress screen, which count every Run and are
never evidence)

**Graduation Judge**:
Who answers whether a Stage Requirement that holds a judgement has been met. One
typed question per evaluation, put over the Stage's training as a whole — the
Stage Training Record and the candidate Runs, each keyed by its own database id —
answered with a calibrated probability rather than with text
([ADR 0023](docs/adr/0023-the-graduation-is-a-typed-judgement-the-debrief-is-prose.md),
[ADR 0024](docs/adr/0024-the-requirement-is-judged-over-the-training-not-run-by-run.md)).
It is one question and not one per Run because a Requirement about a span of weeks
has no per-Run answer: no single Run shows four weeks of anything.
It is asked before the coach writes anything, and the coach is then told the
answer as a fact — so the debrief can say "you have finished this Stage" without
the coach having any say in whether that is true. It is never asked about a Walk,
an Open Run or a Requirement stated in numbers, so there is nothing for a rule to
forbid. A judge that cannot be reached ends the whole evaluation; a judge that
says no is an ordinary answer and the evaluation carries on.
_Avoid_: graduation guard, evidence naming, naming the evidence (all three named
the apparatus this replaced — the coach set a flag, copied timestamps back as its
evidence, and the app resolved every name; none of that exists). Do not say the
judge names, picks or points at the Run that graduated a Stage: it answers about
the training and names no Run of it. Do not say the
**coach** decides a graduation: the coach writes the debrief and prescribes the
intervals, and decides nothing about a Stage.

**Plan Completion**:
The runner finishing a whole Plan: they cleared the last Stage's Requirement and
there was no Stage after it. Recorded at the moment it is granted — the Plan, the
day, and the effort in seconds — and never worked out from history afterwards.
Where the last Stage's Requirement is a judgement, the Graduation Judge grants it
and no time is recorded: the card names only the day (#517).
Granted once per Plan: a later Run clearing the bar again moves nothing and says
nothing, because this records the day the Plan ended and not the runner's best.
A Plan already finished is not put to the judge again.
Never taken back by the app, and carried in the archive;
the one thing that cancels one is the runner moving themselves back off the last
Stage of that Plan (#235), because a runner standing in Stage 2 has not finished
it. The runner stays in that last Stage
with its Workouts and their standing Prescription; what changes is that the card
stops calling it something to achieve, the already-beaten line is no longer shown
on it, and the coach is told (#294).
_Avoid_: graduation (a graduation moves a runner to the next Stage; there is no
next Stage here), finishing a Stage, maintenance mode

**Moving Back a Stage**:
The runner putting themselves back on a Stage they have already left, by hand,
off that Stage's own card on the Training Plan screen
([ADR 0020](docs/adr/0020-a-graduation-is-the-apps-to-grant-and-the-runners-to-undo.md)).
The app grants a graduation forwards from evidence and never withdraws one; this
is the only way back, and it belongs to the runner. Offered on the Stages behind
them and never ahead — moving forward by hand would hand out a graduation nobody
earned — and offered for ever, with no reason asked for and none recorded, because
the errors it exists for are noticed late. It touches no Run: no Best Effort is
given back, no record is withdrawn, and the Stage each Run was recorded under is
unchanged. What goes with it, in one write, is the standing Prescriptions, a Plan
Completion of the Plan being moved within, and the standing debrief. The Stage
landed on is live again and re-graduates only when a new Run answers its
Requirement, since a graduation is never granted from a pass over history (#235).
_Avoid_: revert, downgrade; and demote and rollback, which are both
already taken — a Promotion is the foreground service's (see **Promotion**) and a
rollback is the coach's previous Prescription (#156)

**Workout**:
The planned shape a Run may follow — its intervals, durations, and targets —
taken from the training plan.
_Avoid_: session, plan (the Plan is the whole schedule of Workouts)

**Test**:
The one Workout of a Stage that exists to answer its Requirement — a 5K run
flat out, with no warm-up or cool-down inside it. Named by the plan and never
inferred from its shape. Every Run writes down the Workout it followed, so when
the runner last ran a Test is read off history and never stored — the last Test
of any Stage, since the Test that graduated one was still a test (#292). The
app says a Test is due three weeks after the last one, held while Form is below
−10, and it stays pickable on any day either way — a prompt, never a gate. A
Test that misses the bar is still a Test: it states the gap, resets the three
weeks, and changes nothing else. A Test abandoned partway is not one: to have
been the Test a Run has to cover the Requirement's distance, or failing that
last nine tenths of the Workout's own length.
_Avoid_: time trial, assessment, benchmark

**Hard Session**:
The Quality Workout of a Stage that is not its Test — the one hard day a runner
can pick on any day of the Stage, as against a Test, which the app asks for once
in three weeks. Every Stage has exactly one: Strides on stage 1, Pace Intervals
on stage 2, Threshold Intervals on stage 3. All three are the same five or six
repeats at the next length up, and the stage's own graduation says which length:
stage 2 has to reach a pace it can hold for half an hour, so its Intervals are
two minutes and not twenty seconds. The shape is fixed by the plan and moves for
nothing — the coach adjusts the Long Run alone
([ADR 0006](docs/adr/0006-the-coach-adjusts-the-long-run-only.md)), and no Hard
Session grows with the weeks (#512).
_Avoid_: speed work, quality session (**Quality** is the Run Type, which the
Test is too), and rep — see **Interval**

**Run Type**:
What kind of work a Workout is: Long, Easy, or Quality. It is what makes two
Workouts different in kind rather than only in length. A Stage offers what it
offers and the runner chooses: no Stage owes one of every kind, and no Stage is
held to one of a kind — a Stage with a Test holds two Quality Workouts, its Hard
Session and the Test, so "the Stage's Quality Workout" names nothing (#510).
A *recorded* Run holds no Run Type of its own — it holds the Stage and the
Workout it was started under, and the Run Type is recovered from those, once,
by `TrainingPlanProvider.runTypeOfRecordedRun`. A recorded Run can therefore
have no Run Type at all, and that is a fourth answer rather than a missing one:
an Open Run, a Run that skipped the plan, a Run under a Workout no Plan holds
any more, a Run made under the Desk Test plan, and a Walk are all **Other**,
which is the word History prints on it (#447). The Desk Test plan has to be
named: it is still held, so its Workout resolves and says Long, and only its
plan id tells a validation Run from a day of training. Nothing is ever inferred from how far or how fast a Run turned out.
_Avoid_: category, workout type, session type

**Pick**:
Which of the Stage's Workouts today's Run follows. Made fresh each time and
worth only as long as the screen that made it — the Plan is a menu, so there is
no place in it to keep ([ADR 0005](docs/adr/0005-the-plan-is-a-menu-not-a-cursor.md)).
_Avoid_: choice, selection, current workout

**Phase**:
Which of a Run's three stretches it is in: warm-up, main, or cool-down. Every
Run has all three in that order; only the main one is open-ended.
_Avoid_: stage (a Stage is a block of the training Plan), segment

**Interval**:
One run or walk stretch inside the main Phase, repeated as the Workout
prescribes. Only a Run following a Workout has any.
_Avoid_: rep, segment, split (a Split is a kilometre of distance)

**Trigger**:
The moment a Run's heart rate has sat outside its target band long enough for
the coach to speak. A record of where heart rate went, and never a verdict on
the runner: a Trigger says a line was crossed, not that anyone struggled,
stopped, or failed.
_Avoid_: breakdown, poor tolerance, strain, cap, HR event

**Reserve**:
The gap between the runner's stated Max HR and their stated resting heart rate —
the range every zone edge is a percentage of ([ADR 0004](docs/adr/0004-zones-from-heart-rate-reserve.md)).
Both numbers are measured and stated, never guessed; with no resting heart rate
stated the Reserve is the whole of Max HR, which is exactly the model that came
before.
_Avoid_: HRR, working heart rate, Karvonen

**Split**:
One completed kilometre of a Run, and the pace it was covered at. Measured by
distance, unlike an Interval, which is measured by time. A Split also knows the
stretch of the clock it covers and the moving time its pace was quoted against,
because the Export writes those down as a lap and only the walk that cut the
Split knows where the kilometre was crossed (#218).
_Avoid_: lap, mile — except inside the FIT Export, where `lap` is the format's own
word for its message and using any other would be a name that matches nothing in
the file (`FitLap`, `LapMesg`).

**Break**:
Any stretch of a Run the recording does not cover — a Pause or an Outage.
Nothing that reads the *shape* of a Run may join across one: no line is drawn
over it, no climb is banked across it, no window of pace or height reaches
through it. That is the whole of what a Break withholds; whether it carries
ground is a question about which kind of Break it is
([ADR 0010](docs/adr/0010-the-track-is-the-record-of-a-break.md)).
_Avoid_: dropout (a Strap drops out; a recording breaks), blackout

**Pause**:
A Break the Run wrote down — held down by the runner or reached automatically.
The Run's clock stops, GPS is torn down, and the runner was not running, so a
Pause carries no ground at all and no seconds the Run counted. The recorder
writes one down as it ends, with the instants the Run's clock stopped and
started, so a Run with no GPS has its Pauses too
([ADR 0018](docs/adr/0018-a-pause-is-written-down.md)).
_Avoid_: stoppage, rest stop

**Outage**:
A Break nobody declared: the signal was lost while the Run carried on — a
tunnel, a stairwell, a built-up street. The runner did cover that ground, so an
Outage carries the straight line between the fixes either side of it, which is
never longer than the route they really took, and the seconds that line was
covered in when it was covered fast enough to be running
([ADR 0012](docs/adr/0012-an-outage-is-a-leg-like-any-other.md)). What it does
not carry is a route, which is why it is still a Break.
_Avoid_: signal loss, GPS drop

**Covered**:
How far a Run went: the ground it went over, or the Stated Distance where a
treadmill reported it. Measured one way by every path that measures it — the
live recorder, the rescue of an interrupted Run, and the Splits table alike — so
a Run's Splits total the distance printed above them
([ADR 0010](docs/adr/0010-the-track-is-the-record-of-a-break.md)). Every stretch
between two fixes counts for the ground it holds, including one whose two fixes
share a timestamp: that stretch has no speed and so bends no pace line, but the
runner did reach the far end of it
([ADR 0021](docs/adr/0021-a-leg-stamped-one-moment-is-ground-without-a-speed.md)).
_Avoid_: total distance, actual distance

**Stated Distance**:
How far a treadmill Run went: the number the machine's console showed, told to the app by the
runner. Stated rather than measured, exactly as a Max HR or a resting heart rate is — the app never
works it out and never guesses it, and a Run nobody stated one for has no distance at all rather
than a distance of zero. Every rule that counts distance counts a stated one
([ADR 0008](docs/adr/0008-a-stated-distance-is-a-real-distance.md)). It buys no Best Effort: a
measured one needs a route to find a stretch inside, and a Stated Best Effort is a claim of its own
that this one neither makes nor implies.
_Avoid_: manual distance, entered distance, treadmill distance

**Route**:
A course the runner keeps: a line to follow, how far it goes, and how much climbing it holds. A
plan rather than a recording — it may be run many times or never, and it carries no time, no heart
rate and no date it happened, because none of that is true of it yet. Having no recording behind it,
it has no Breaks either: the segments a file arrives in are joined, and its distance and climb are
worked out once and banked rather than re-measured on read
([ADR 0014](docs/adr/0014-a-route-is-a-plan-not-a-recording.md)). A Route _is_ its line, so a file
drawing a line already kept is that Route rather than a second one — it adds nothing, and where it
measures the line differently it re-measures the Route the runner already has. Imported from a GPX
file (#54), or traced off a Run the runner has already been for (#55) — the same course either way,
thinned to its shape and joined across the Pauses, because a Route is where the line goes and not
what happened on it. A course already kept is not kept twice, whichever door it comes in by — with one
residue: a course saved from a Run before #354 holds a line its own Run's GPX can no longer draw, so
handing that GPX back writes a second row over the same ground. The app does not merge the pair, which
would be it choosing which of the runner's courses is the real one; it **says so when the second row
lands**, naming the course already kept, and the runner deletes whichever they do not want (#402). Deleting one costs no Run
anything: nothing in the library points at history and nothing in history points back. A Route may
carry a **Family** name, which groups it with the other lengths of the same route (#421) and changes
nothing else about it — its line, its numbers and its Runs stay wholly its own. Its own page lists the
Runs on it: the ones remembered on it (**Routed Run**) and, since #74, the ones **recognised** on it
by shape. Neither writes anything into the library, so deleting a Route still costs no Run anything.
Which length of a family its page opens on is the one **run most recently by either reading** (#436):
"the rung they were on last" is a question about ground covered, so a length nobody ever picked at
START still wins it.

A Route has a **usual way round**: the order its line is kept in, unless the runner has **flipped**
it (#466). Its page draws arrows along the line pointing that way, and names the start (#465). A flip
is one bit beside the line and never a rewrite of it — the line is the Route's identity, so a flipped
course is still the course its file drew, and handing that file back finds it. The pre-run switch
"Run it backwards" is against the usual way; what a Routed Run writes down is against the line as
kept, so flipping a course later changes nothing any Run says about which way it went.
_Avoid_: reversed route (for a flipped one — it is the same Route, turned round), path, and **track** — a Track is what a Run recorded of where it went, and the two must
not be confused even in code (`TrackPoint` belongs to a Run). "Course" is fine, and is the word for
the line itself as against the whole record of it. The `Routes` object under
`navigation/` is the app's list of screen addresses and is a different word that happens to be
spelled the same.

**Family**:
A name the runner types onto two or more Routes to say they are the same route at different
**lengths** (#421) — the Cuckoo Trail at 5 km, 8 km and 12 km, as the same trail run further each
time. A name and nothing cleverer: two Routes are siblings because they carry the very same family
text, never because their names look alike, and nothing in the app ever guesses a family from a
Route's name. A wrong guess splits what the runner meant and joins what they did not, which is worse
than no grouping at all.

Each **length** is a whole Route in its own right — its own line, its own banked distance and climb,
its own remembered Runs and its own best time. No length is a parent, a child, or a truncation of
another: the 8 km version is a real line drawn over the 8 km of ground, which is the only way its map
and its climb can be true of it. A family therefore owns no distance, no climb and no best time of
its own; it is a heading over Routes, not a Route.

What it buys is the library, which shows one row per family — the name, how many lengths, and the
range they run between — instead of one row per length; and the Route's own page, which grows a row
of length chips and opens on the length run most recently, or the shortest where none has been run.
A family of one is drawn as a plain Route, because there is nothing to group and "1 length" would be
a heading over a single course. The name stays on the row, so drawing the second length turns it back
into a family with no retyping.
_Avoid_: route group, variant, sub-route, parent route, child route, and auto-grouping of any kind.

**Routed Run**:
A Run started on a Route (#56) — the runner picked a course on the record screen before pressing
START, and may have said they are running it backwards. In every other respect it is an ordinary
Run: the same coaching, the same Intervals, the same cues, the same record book. What it has that
other Runs do not is a course written on its row, and a second line on its live map — the Route
drawn in blue, under the amber Track the Run is laying down as it goes, so the plan and where the
runner actually is are told apart at a glance.

Which Route, and never a copy of the line: the library stays the runner's to edit while the Run goes
on, and a Route deleted mid-Run leaves the Run drawing its own Track alone, which costs it nothing
([ADR 0014](docs/adr/0014-a-route-is-a-plan-not-a-recording.md)). It is written down at START and
nothing ever moves it, because what a Run set out to do cannot be recovered afterwards — a Run that
happens to cross a course's ground is not a Run that was following it, which is also why no Run
recorded before this shipped is ever made a Routed Run retrospectively.

A **Recognised Run** is the other, smaller claim, and the two must not be confused (#74). A Run is
recognised on a Route when its shape covered that Route's ground, by the very rule that puts two Runs
in one group of Matched Runs and against a course reduced to waypoints by the very same sampler. It
says where the Run went, which a Track can be asked at any time; being a Routed Run says what the Run
set out to do, which only START can know. Nothing about recognising is ever written down — it is
worked out on read, off the banked shapes, so a course saved today is recognised on the Runs that
already fit it and a course deleted stops being recognised on anything, neither time touching a Run.
A **Course Shape** is what a Route is reduced to for it: the same five places a Run Shape holds, taken
off the line once and banked because no reader may hold two lines at once. A course may be recognised
either way round, because a course is ground with two ends, and the app has let a runner set out along
one backwards since #56 — its usual way round (#466) is a plan for the next Run, not a test of past ones.
_Avoid_: matched route, auto-linked run, and **Routed Run** for a Run that was merely recognised.

**Distance remaining** is how much of the course is left, shown in the corner of the live map and of
the full-screen map, and never spoken (#57). Measured from the nearest point on the course to the
runner's last fix, which is read from around the fix before it rather than against the whole line —
an out-and-back has two pieces of line under the same ground, and the runner is on the one they have
run to. Until the runner has actually reached the course, every fix is read against the whole of it
and equally near places are settled in favour of the earlier one: the walk from the door to the start
is not a claim about which half of a course you are on. Off the course it keeps counting: how far off is too far is **Off course**'s question, asked of the same measurement and answered somewhere else.
_Avoid_: distance to go as a *field*, remaining distance of a Run (a Run has no end to be near), and
anything that turns this number into a milestone the app says out loud.

**Reversed** is the runner's word that they are setting off the other way round. It changes nothing
about the line — the same ground in the same places, so the same line is drawn — and everything
about which way you are *going* along it: the course is handed to the map already turned round, so
distance remaining counts down from the end the runner actually set off at, and its **Turn**s come
in the order the Run reaches them and bend the way the Run takes them — a course run the other way
round turns right where it turned left. A treadmill Run follows no course whatever was picked, there
being no ground under a treadmill for a course to be over.
_Avoid_: guided run, and turn-by-turn — the app reads no map, knows no street and cannot route: it
says where the line the runner chose bends (**Turn**) and that they are no longer on it
(**Off course**), and nothing at all about how to get anywhere. "Following no course" is still
ordinary English and reads the way a Run following no **Workout** does.

**Off course**:
The runner has left the course their Run set out on, far enough and for long enough that they are
told so (#58). Two spoken cues and nothing in between: "Off course." once they have been more than
50 m from the line for 10 seconds, and "Back on course." once they are within 30 m of it again. A
later excursion is told the same way. Deliberately not a running commentary — an intentional detour
costs the runner exactly two sentences. What it never says is *how to get back*: it has the line and
where the runner is, and no notion of the streets between them. Where the line itself bends is a
different fact, and one the app does hold — see **Turn**.

Nothing is said until the runner has first come within 30 m of the course — the same distance
**Distance remaining** already trusts a fix at (#38) — so the walk from the front door to the start
is silent. Detection suspends while the fix is too coarse to trust and while the Run is auto-paused,
and a suspended fix is not measured against the course at all; the 10 seconds start again from the
next fix that is heard, while what has already been said stands. The cues go to the front of the
voice queue ahead of coaching (#53), and, like everything else the app says, never cut off a sentence
already being spoken.

How far off the line the runner is is not measured here — it is the one measurement
**Distance remaining** already takes. What is decided here is when that number is worth a sentence.
_Avoid_: off route, off track (a Track is what a Run recorded), lost, rerouting and re-routing
(nothing is recalculated — the course never changes), and "off course" as a fact about a *Route*: it
is a fact about a runner during one Run, and it lives only for as long as that Run does.

**Turn**:
A place where the course changes direction sharply enough to be a decision, and the two things said
about it: "Turn left in 50 metres." as the runner comes up to it, and "Turn left." 15 m short of it
(#456, #498) — short, because a runner on the far pavement reaches the real corner before their place
on the line does, and a cue said on the line's own corner reached them after they had turned. It
is arithmetic on the line the runner already keeps — no map, no street names, no internet — so a
Turn is a fact about the *course* and never about the ground: the app says where the line bends, and
the runner is the one who can see whether there is a gate there.

Found on the course's shape rather than on its every place, a bend of 45 degrees or more being a
Turn and anything gentler a bend in a road. Turns less than 50 m apart — a roundabout, a chicane, a
dog-leg round a building — are one instruction, spoken at the first of them, because they are one
decision.

Every rule **Off course** keeps, a Turn keeps: silence until the runner has first come within 30 m
of the course, silence on a fix too coarse to trust and while the Run is auto-paused, nothing said
twice, and a cue withdrawn rather than spoken if the Route changes shape or leaves the library while
it waits (#377). Coming back down an out-and-back is *forward* along the course, so its Turns are
behind the runner and stay silent. A cue about ground already covered is dropped rather than said
late. Turns are **in addition to** the two Off course cues, not instead of them: missing a Turn still
earns "Off course.".

Honest wander off the line is not asked about; having left the course is. A course drawn down the
middle of a road leaves honest running tens of metres out — the same running **Off course**
deliberately tolerates — and that runner needs the Turn told to them most of all, so every wander
Off course calls being on the course still earns its Turns. Past that same distance nothing is said
and nothing waiting is kept: where a fix sits on the course is read from around the fix before it,
so a runner far from the line is placed at the nearest thing the window covers, and the nearest
thing to somebody who has sailed past a turning is the very turning they missed. Coming back is a
re-anchoring against the whole line, and it is silent about every Turn the runner did not reach —
they did not run that stretch — while a Turn still in front of them is announced normally. A jump
past the far edge of that window — a Pause spent in a car, a tunnel — is the same re-anchoring and
the same silence: the answer is then the edge itself rather than a place, and an edge can be a
corner the runner has already turned (#461).
_Avoid_: turn-by-turn and directions as names for it, waypoint, junction, and street name of any
kind (the app knows none); and **Turnaround**, which is the halfway point of an out-and-back Run the
app announces (#208) and is nothing to do with the course. A Turn is spoken at the *navigation*
level of the voice queue, which is that level's own name and not a name for this.

**Segment**:
A stretch of ground the runner has named — "Cemetery Hill" — cut out of one Run they actually ran
(#69). Neither a Route nor a Run: a Route is a line somebody else drew and a Run is one outing, while
a Segment is a _place_ the runner expects to cross again. Its geometry is a slice of a real recorded
Track, never drawn freehand and never taken across a Break — a stretch marked either side of a Pause
or of lost signal is refused rather than joined, because the straight line over one is ground nothing
witnessed. That geometry is copied onto the Segment's own row rather than read back out of the Run,
which is what lets it outlive it: deleting the Run it was traced from forgets where it came from and
keeps the place. Timed against every Run that crosses it — see **Segment Effort**.
_Avoid_: PR segment, lap, split (a Split is a kilometre of one Run), and **track** for the same
reason a Route avoids it. A GPX file's own `<trkseg>` is a "track segment" of that file's making and
has nothing to do with this word.

**Segment Effort**:
One time a Run went over a Segment (#70) — a fact about a Run *and* a place, not about either alone,
which is why it is banked rather than worked out on read. A Run holds one for every time it crossed
the stretch, so a Run up the hill three times holds three. What counts as having crossed it is a gate
at either end with a corridor between them: the runner has to pass within about thirty metres of the
Segment's start, stay on its line — a GPS blip flung sideways for a second or two is forgiven, a
shortcut that skips part of it is not — and come out within about thirty metres of its end, the same
way round. The time is the wall clock between the two gate crossings, worked out between the fixes
either side of each gate rather than at the nearest one. A Segment's **PR** is the quickest effort
ever run at it, and a tie leaves it with the earlier one, as the record book does. Eligibility is the
record book's: a Run still being recorded holds none, a treadmill Run holds none because it has no
Track to put to the ground, and a **Walk** holds none — so marking a Run a Walk takes its efforts off
every Segment, and unmarking measures them again. Creating a Segment measures the whole of history
against it, so it arrives with its efforts and its PR already on it; measuring the same Run against
the same Segment again replaces what was there rather than adding to it, which is what makes any
scan safe to run twice. Both sides carry the debt until it is paid — a Segment that has never been
walked against history and a finished Run that has never been walked against the Segments are each
picked up at the next launch, which is how a Segment cut before efforts existed gets its own, and how
a walk lost to a process being reclaimed is made good. The matching engine calls one a *traversal*
until it is written down, because until then it is a finding about a track rather than a row.
An effort that stands in the quickest three ever run at its Segment holds a **Medal** there — the
same three metals the record book hands out, and shown in the same discs — which is what a Run's own
page says about the ground it went over (#71). It is a **Medal** and not an **Achievement**: an
Achievement is a place at one of the seven **Records**, which are facts about whole Runs, and a
Segment is not one of them. The places are worked out from the efforts on every read rather than
banked, so throwing a Run away hands its places straight on to whoever was behind it and no ghost is
left holding one. A Segment's own page ranks its efforts quickest first and puts the metals on the
top ten of them, and where there are more than ten it lists every one of them again underneath,
newest first — the ranking cuts the top of the page and never the runner's history. It also draws
the times behind them against the calendar they were run on (#72) — one point per day, at that day's
quickest, because two efforts sharing a date have nowhere to sit apart on a calendar. A Segment run
on fewer than two days has no trend to draw and is shown as a list alone.
_Avoid_: Best Effort (a stretch of one Run at a record distance), attempt, lap, and the bare word
"Effort", which is what the runner rates a Run out of ten. A Segment Medal is not an **Achievement**
and a Segment is not a **Record**.

**Matched Runs**:
Runs that went over the same ground, recognising each other by their shape alone (#73). Nothing is
named and nothing is saved: a Segment is a place the runner cut out and named, and a Route is a
course somebody drew, but a group of Matched Runs is neither — it is a fact about two recordings,
worked out from them and never declared. It may be *recognised* as a Route without becoming one
(#74): the library is asked what this ground is called, and the answer is a name to print, never a
row written. Two Runs match when their starts and their ends are within
a hundred metres of each other, their totals within a twentieth, and the ground between them was
covered in the same order — which is what makes a loop run the other way round a different route,
and a longer Run through the same two ends a different route again.

**A Run's shape** is what that is asked of: the Run reduced to five places evenly spaced by the
ground it covered, banked once because taking it means reading a whole track, and taken again
whenever the runner's word about the Run changes. A **Run Shape** is not a Route: it has no name,
the runner never sees it, and it is only ever compared with another one. The group itself is never
stored. It is worked out on every read, from the shapes, which is what makes deleting a Run take it
straight out of every group and makes running the measurement twice cost arithmetic and nothing
else. A Walk holds no shape, on the rules a Segment Effort keeps, and neither does a treadmill Run
or a Run too short to hold a route.

On screen the runner is told which run of the route this one is — "your 14th run on this route" —
with their pace over the calendar under it, and the whole card opens the list of them. Where the
library holds a course over that very ground the card uses its name instead — "your 14th run on the
Cuckoo Trail" — which is the same fact in the runner's own words (#74, **Recognised Run**). "This
route" is what it says when there is no such course, and it stays the honest word for that case: a
**Route** in this app's own language is the kept course of the library (#54), and nothing about a
matched group is kept. Naming one changes nothing about the group, which is still worked out from the
shapes and would stand if the course were deleted. Below two Runs there is no card at all.
_Avoid_: route group, auto-route, saved route (nothing is saved), and **Route** as a name in code
for any of this. Writing a shape down with `RoutePolyline` is not a breach of that: it is the app's
one encoding for a line, used by a Route, a Segment and a shape alike, and naming it twice would be
the actual mistake.

**Export**:
A finished Run written out as a file for somewhere else to read (#84, #218). Two
formats, and the runner picks at the moment they share. **FIT** states the Run: its
own distance, its own Duration and Moving time, its own Splits as laps, and one
moment per second anything was recorded for — so a Run with no GPS at all is a whole
file, and so is one with neither Strap nor GPS, which states its summary and holds no
moments at all (#329); nothing is re-derived
([ADR 0017](docs/adr/0017-an-export-states-the-run-it-does-not-imply-it.md)). **GPX**
implies it: places and times only, and it needs a position for every moment, so a
treadmill Run has nothing to put in one. FIT is offered first for both reasons. An
Export is a copy handed on, never a record: it is written into a cache the phone may
reclaim, and nothing in the app reads one back.
_Avoid_: backup — that is the monthly Archive (#85), which is the whole database and
is a record; and import, which is how a Route arrives (#54) and goes the other way.

**Effort Score**:
What a Run cost the runner, as one number: every second weighted by the Zone it was spent in — 1
through 5, and nothing at all below Zone 1, because idling is not training. Weighted second by
second and never off a Run's average heart rate, which is what lets a run/walk Run score its running
as running instead of having the walk breaks averaged into it. Banked when the Run finishes, and
absent rather than zero on a Run that recorded no heart rate at all. A Run finished before the Score
existed is scored afterwards from the beats it kept, so history carries the same number as today's
Runs; that pass re-derives its own work list from the Runs still missing a Score, which is what makes
it safe to stop half way through and to run again. A week's total is the sum of the Scores in it, so
a week holding a Run that wore no Strap is **measured in part**: the total is a floor under what was
run and never a ceiling. Every reader shown one is told the number is short — in its own words, but
never left to infer it, because unmarked it reads as a lighter week than the runner had (#247).
_Avoid_: suffer score, relative effort, training load; and on screen, the bare word "Effort", which
is already what the runner rates a Run out of ten. A Best Effort is a different thing again — a
stretch of a Run rather than a number about the whole of it.

**Walk**:
A Run the runner has said they walked. One mark on a whole Run, set on the "How
did that feel?" sheet at the finish and changeable on the Run's own page for
ever afterwards; never inferred, because nothing in a stored Run distinguishes a
walk from a run and guessing would rewrite curves nobody asked to change. Its
Effort Score is untouched — the heart really did do that work — and what changes
is who reads it: the whole Score builds Fitness, and a quarter of it is carried
into Fatigue, because the fatigue that degrades a runner's form is largely
mechanical and walking barely pays it. A Walk counts towards Goals, fills the
weekly volume bars and is marked as one in the History list. It takes no Best
Effort and no record of any kind, completes no prescribed Workout and graduates
no Stage, and it reaches the coach named as a Walk. A mark made on the finish
sheet is in before the Run is judged at all: the Run's Stage is settled when that
sheet closes, not at STOP, precisely so that a walk cannot graduate a Stage a
moment before the app is told it was one (#297). Marking one takes back the
medals it held, through the same mend a deletion owes; it does not move the runner off a
Stage they have already graduated onto — that is theirs to do (#235), and a mark made afterwards — on the Run's own page —
does not re-run the Run's own judgement, so what it buys is every evaluation
after it. Curves are worked out on read, so marking a session
from three weeks ago moves every Fitness, Fatigue and Form number from that day
forward — silently, because they are a live read of the truth and the
alternative is freezing numbers we know to be wrong.
_Avoid_: Run Mode (treadmill or outdoor) and Run Type (Long, Easy or Quality),
both of which are already taken and neither of which this is; walk mode, which
says it is chosen before a Run rather than after one; and using the word for the
walk stretches inside a run/walk Workout, which are Intervals and bank full
Fatigue.

**Fitness**:
What the runner has built: their Effort Scores averaged over the last 42 days,
with the recent days counting for most, and every Score in full — a Walk's
included. Slow to move by design — six weeks of training is what it takes to
raise it, and a fortnight off is what it takes to lose much of it.
_Avoid_: CTL, chronic load, form (Form is the difference between this and
Fatigue)

**Fatigue**:
What the runner is still carrying: the same Effort Scores over the last 7 days,
except that a Walk pays only a quarter of its Score in here. The same arithmetic
as Fitness on a shorter memory, so a hard weekend shows up here within days and
in Fitness barely at all.
_Avoid_: ATL, acute load, tiredness

**Form**:
How fresh the runner is today: yesterday's Fitness less yesterday's Fatigue.
Yesterday's rather than today's, because freshness is a question asked in the
morning, before today's Run has cost anything. Above +10 is fresh, below −10 is
fatigued, and the band between is neutral.
_Avoid_: TSB, training stress balance, freshness as a name for it — "fresh" is
one of its three verdicts, and the number itself is Form

**Goal**:
A standing target the runner sets themselves: this much distance, time or Runs
in a week, a month or a year. One per period-and-metric pair, and recurring —
there is no end date and no copy per period, so a week ends and the same Goal
measures the next one. Where they stand against it is worked out from their Runs
on read, so editing a Goal re-measures the period they are in as well as the ones
to come. Every finished Run counts towards one, walk and treadmill alike; a Run
whose distance nobody measured adds its time and its one to the count and nothing
to the distance. The coach is told where the runner stands against each one, in
the period it is being measured over, so a debrief can read a hard week as the
week the runner meant to have — and told just as plainly that a Goal is the
runner's own target and not the plan's: it graduates no Stage, and a shortfall is
never work for the coach to make up, because a Goal is chased across a whole
period and never bought with one harder Run (#83).
_Avoid_: target as a name for it (a target is what a Goal holds), challenge,
streak, objective

**Today**:
The calendar day the runner is in, and the zone that day is read in. Observed,
never captured: anything that needs the zone asks the phone for it at the moment
it answers, rather than holding the one it started with — and the same for the
clock a sleep to midnight is aimed at. It is the one input to a rule that moves
on its own, in two ways at once: midnight arrives, and the runner can fly. A
zone taken once and held for the life of a screen answers a runner where they
took off from, a calendar day out (#299). Because it moves on its own, both of its
movements are inputs a reader is woken by and not readings a reader remembers to
take: the turn of the day, and the phone changing zone (`ZoneChanges.kt`). A
reader built only over database flows would otherwise hold its answer until some
Run moved, which on a flight is hours (#320).
_Avoid_: the device timezone, the current date

**The day a Run happened**:
The calendar day the runner would say they ran, and the exact opposite of **Today**:
captured, never observed. A Run writes down how far east of UTC its runner's clock
was the moment START was pressed, and every reader that places the Run on a day —
the weekly bars, the Progress curve, the Goals, the Stage's Test clock, the day a
finished Plan is recorded on, the exported file's name, the date on its own page — reads that
rather than re-reading the start moment in whichever zone the phone is in now. A
Run near midnight otherwise changes the day it happened on the moment the runner
flies, and for a Plan Completion, whose day is recorded once and can never be
re-earned, that change is permanent (#304). A Run recorded before the app kept
this has no stamp and nothing can work one out, so those are still read in the
phone's zone; there is no backfill, because the only offset a backfill could write
is a guess at today's. It follows that a Run's day can honestly lead **Today** by
one — a runner who ran on Saturday evening in Sydney and landed on Saturday
morning in London — and the guards that keep a slipped phone clock out of the
week's totals allow exactly that one day and no more.
_Avoid_: the run date, the session timezone

**Best Effort**:
The fastest continuous stretch of a Run covering one of the record distances —
1 km, a mile, 5 km, 10 km, a half marathon — measured on the clock, so a walk
break inside it counts against it. Found anywhere in the Run, not at the Split
boundaries, so a fast middle section counts. Measured off the Run's route, or a
Stated Best Effort where a treadmill Run has no route to measure. A Walk holds
none: a walk taking a "fastest 1 km" makes the trophy case meaningless.
_Avoid_: PR, personal best (a Best Effort is only a claim until it places)

**Stated Best Effort**:
A Best Effort a treadmill Run is told it holds: one of the five record
distances, and the time the console showed for it, read off the machine by the
runner. Stated rather than measured, as a Stated Distance is, and never worked
out from a Run's distance and duration
([ADR 0015](docs/adr/0015-a-stated-best-effort-is-read-off-a-console-not-off-an-average.md)).
A Run may hold one at each of the five distances, and no one of them says
anything about another. It places in the record book exactly as a measured Best
Effort does.
_Avoid_: manual split, entered PB, treadmill best effort; and "lap time", which
is what the console calls it rather than what the app keeps

**Record**:
One of the seven things a Run can be the best at: the five distances, and the
longest Run by ground covered and by the clock. The book keeps the all-time top
three at each, as Medals. Every Run's claim at every Record it contested is kept
as well, medal or none — the same measurement stored deeper, written by the same
code in the same commit, never a second reading of the Run. That is what lets a
Record's own page show the all-time top ten and chart how the runner's best has
moved across the calendar (#75), neither of which a book three deep can answer.
_Avoid_: PB, milestone, trophy

**Achievement**:
A Medal one Run holds at one Record — the only part of a Run's page that is
banked rather than worked out on read, because it is a fact about a Run relative
to every other one.
_Avoid_: award, badge

**Medal**:
Where an effort placed: gold, silver or bronze. There is no fourth place. Handed out at a **Record**,
where it is banked as an **Achievement**, and at a **Segment**, where it is worked out on read from
the **Segment Efforts** themselves (#71) — the same three metals in the same discs either way,
because a place is a place and a runner should not have to learn two of them.
_Avoid_: rank, position

**Debrief**:
The sentences the runner is shown after a Run, in the card on the Today screen.
One slot, two writers, and the card says which: the coach writes one to explain
its Prescription, and the app writes its own for the things that are not the
coach's to judge — a Stage granted, a Plan finished, a Test short of its bar
([ADR 0016](docs/adr/0016-a-requirement-stated-in-numbers-is-not-the-coachs-to-judge.md)).
Whose it is is stored beside it when it is written, never worked out afterwards
from how the words read: the app's own congratulation under the coach's name
hands back, on screen, the attribution the rule took away — and a runner with AI
sharing switched off must never be congratulated by a coach they never turned on.
_Avoid_: coach message as a name for the whole slot (only the coach's Debrief is
the coach's; the preference key is still spelled `latest_coach_message`, from
when the coach was its only writer), summary, feedback.

**Run Summary**:
The AI's few sentences about one Run, at the top of that Run's own page (#76). A plain-English read
of what stood out — the pace and heart rate in context, the Effort Score, any Records or Segment
medals it took, and how it went against the runner's usual on the same matched route. Written the
first time the Run is opened and kept for ever afterwards, so a page opened again costs nothing and
reaches nothing, and a Run nobody ever opens is never sent anywhere at all. What the model is told is
a pure function of stored facts, and a fact that does not exist is left out rather than sent as an
absence. It is written only once every debt the Run carries is paid — its record scoring, its Segment
walk, its shape, and any wholesale re-measuring of history — because words kept for ever must not
describe a Run that was still being measured. Sending it needs two yesses: the Run's own consent,
stamped at START, and AI sharing still being on now. Never a **Debrief** and never a **Prescription**
— it describes one Run and prescribes nothing, and it is shown on that Run's page rather than on the
Today card. The runner can ask for it again, which replaces it; a Run whose summary could not be
written holds none rather than an empty one, and the rest of its page is untouched.
_Avoid_: AI insights, analysis, review, debrief (a Debrief is the sentences after a Run on the Today
screen), and "recap" for the card's own title.

**Prescription**:
What the AI coach writes after a Run: the intervals and target zone for the next
Workout of one Run Type, and nothing else. The coach holds one per Run Type —
three independent slots — so a Prescription applies only to its own kind of
session and can never land on another. Only the Long slot is ever written: the
coach decides whether to evaluate a Run by its Run Type, and adjusts the Long Run
alone ([ADR 0006](docs/adr/0006-the-coach-adjusts-the-long-run-only.md)). Dated,
replaceable, and never a setting — the coach prescribes work, it does not
configure the app. It stands on the Runs the coach was shown to arrive at it, so
deleting one of them takes it back to the coach's previous Prescription, and to
the Stage's own Workout only when nothing is left standing
([ADR 0013](docs/adr/0013-a-prescription-stands-on-the-runs-it-was-shown.md)).
_Avoid_: AI adjustments, AI intervals

**Ceiling**:
The most total time the next Run's Prescription may come to: 110% of the longest Run in the last
30 days, warm-up and cool-down included. None with no recent history. The coach is told it in the
briefing, and the app trims any Prescription over it, except that the Workout floor
outranks it, and the briefing tells the coach so.
_Avoid_: cap, limit

**Strap**:
The Bluetooth heart-rate sensor worn on the chest. A sensor the Run reads, not a
gate the Run waits on. What it says is averaged over five seconds before the
coach reasons about it, and that average is a fact about the Strap rather than
about who is listening — it keeps moving through a cool-down and with coaching
off ([ADR 0011](docs/adr/0011-the-smoothed-reading-belongs-to-the-strap.md)).
_Avoid_: device, monitor, HRM

**Acquisition**:
The attempt to get a Strap connected: scanning, connecting, or retrying. In
flight until the Strap is connected, given up on, or blocked. Those six are its
whole vocabulary — Scanning, Connecting, Connected, Retrying, Gave up, Blocked.
Scanning, Connecting and Retrying are the in-flight three, and being in flight is
what earns Promotion ([ADR 0007](docs/adr/0007-acquisition-is-a-rulebook-too.md)).
Gave up is not the same as idle: it is the end of a chase, and nothing starts
another from it.
_Avoid_: pairing, connecting (as a noun), chasing

**Promotion**:
The state of running in Android's foreground — persistent notification and wake
lock together. Earned by a live Run or an in-flight Acquisition.
_Avoid_: foreground state (Promotion is the whole of it, not the Android flag)

**Run Journal**:
The app's own record on disk of the events that decide whether a Run is
recording — the Run starting, pausing, resuming, stopping and being finalized;
the Promotion being taken, refused or handed back; the service coming up and
going down; the Strap arriving, leaving or being given up on. One plain-text
line each, wall clock first, naming the Run it happened to. It exists because
Android's log buffer holds about two hours and a Run plus the walk home is
longer, so the minute that would name a cause has rolled off before anyone
looks (#309). Bounded and rolled, carried in the archive, and written on a
thread that outlives the service — a line recording a teardown must not be
cancelled by the teardown it records. Nothing reads it back to make a decision:
it is for a person or an agent to read over `adb` (#310).
_Avoid_: log, logging, telemetry, audit trail

**Simulation**:
A developer mode that feeds fake heart rate in place of a Strap, so the app can
be exercised without hardware.
_Avoid_: demo mode, test mode, fake mode

**Simulation Run**:
A Run recorded with **Simulation** on when it started. It is kept in History and
can be opened and deleted, is tagged "Test" on screen, counts toward nothing
(Fitness, Fatigue, Form, weekly totals, records, Goals, Stages, leaderboards)
and is never AI-eligible. Not a Stage's **Test**: "Test" is only the tag's words.
_Avoid_: test run, demo run, fake run

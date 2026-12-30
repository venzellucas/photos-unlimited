# EGM-lite checklist: Free up with a very long queue

> **BLUF:** One lost connection, one "slow down" from Google or the 25-minute limit ended a
> long Free up run, sometimes with a photo between deletion and re-upload. Runs now wait and
> retry, continue by themselves, and say why they stopped.

**Report.** A phone with a very large library could not get through Free up. The exact message
on that phone is unknown; the causes below were reproduced in 1.2.1 with an in-memory Google.

| Fault in 1.2.1 | Result |
| --- | --- |
| None, 300 photos | All done |
| One socket timeout | Run ended as "Paused" (`SocketTimeoutException` is an `InterruptedIOException`) |
| One HTTP 429 after a deletion | Run ended; one photo only on the phone until resumed |
| One HTTP 503 on a download | That photo failed permanently |
| 25-minute limit | Run ended; nothing continued it |

Approved on 2026-12-30: retry, continue automatically, show progress and the real reason, keep
one photo at a time, stop everything when a replacement uses storage, make the test permanent.

## Targets

- [x] `ReclaimLoop` (new, pure Java): the queue, the retry rules and the "one item in flight"
      rule. A step is never repeated blindly: `ReclaimEngine` looks up the item's state first.
      It also closes a gap where a second original could be removed while the first one waited
      for Google.
- [x] `ReclaimRun` (new): one pass, shared by the service and the job.
- [x] `ReclaimJob` (new): continues after a limit or an interruption, never after a pause, a
      charged item, or a lost sign-in. Gives up after six runs that moved nothing.
- [x] `ReclaimService`: 5-hour limit (Android allows 6 a day).
- [x] `ReclaimEngine.download`: a temporary failure no longer counts as "no matching copy".
- [x] `ReclaimRemote.lookup`: an unfinished library scan means "later", not "missing".
- [x] Progress, retry and stop reasons in five languages; README bullet in five languages.
- [x] Found in review and fixed: Resume disappeared once 20 newer items were done (already in
      1.2.1); reconnecting was refused while a photo was in flight (already in 1.2.1); the
      continuation is tied to its account; a run stops at the deadline, not one pass later;
      leftover recovery survives a timeout.
- [x] Android held an ordinary job back for more than 9 minutes on the test emulator, so a run
      that made progress asks for an expedited job, and opening the app resumes at once.
- [x] `ReclaimLoopTest` and `BulkReclaimInstrumentedTest`, plus all existing tests.
- [x] Two independent reviews of the diff.
- [x] Live on the test account. 1.2.1 with a healthy connection: 200 of 200 in 18 minutes. Fixed
      build, with 20 requests made to fail and a stop after 3 minutes: it continued by itself
      and finished 165 of 165, one upload each, none charged. This run predates the last four
      review fixes, which the automated tests cover.

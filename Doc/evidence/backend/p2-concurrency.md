# P2 - SQL Server concurrency proofs (evidence)

Generated from a real run of `cd backend && ./gradlew clean build integrationTest` (wall time 3m42s including the unit build).
Database: Testcontainers, `mcr.microsoft.com/mssql/server:2022-latest` = **Microsoft SQL Server 2022 (RTM-CU28) 16.0.4325.4**, Linux.
Every database is created by the real `deploy/db/bootstrap.sql` (READ_COMMITTED_SNAPSHOT ON) and migrated by the real Flyway
migrations as `spendguard_owner`; the tests run as the restricted `spendguard_app` login. Every suite asserts
`sys.databases.is_read_committed_snapshot_on = 1` before anything else. No H2/SQLite anywhere.

## Result

| Task | Tests | Skipped | Failed |
|---|---|---|---|
| `./gradlew build` (unit, Modulith, ArchUnit) | 21 | 0 | 0 |
| `./gradlew integrationTest` | 34 | 0 | 0 |

`scripts/assert_gate_reports.py` (the CI gate) output: all five required concurrency suites present, 0 skipped, 0 failed.

| Suite | Tests | Time | Notes |
|---|---|---|---|
| `OutboxClaimIT` | 7 | 80.6 s | 1,000-iteration disjointness run: 80.2 s |
| `RevisionLockIT` | 4 | 32.0 s | reassess 15.4 s, retry 15.0 s (200 iterations each) |
| `BootstrapConcurrencyIT` | 3 | 12.1 s | 10 rounds x 20 concurrent requests: 2.0 s; busy test waits the real 10 s applock timeout |
| `DuplicateApplockIT` | 4 | 2.8 s | 50 iterations: 2.4 s |
| `MigrationIT` | 12 | 1.3 s | |
| `AppSmokeIT` | 4 | 1.1 s | application boots with Flyway + Spring Session on the real DB |

## D2 / SG-002 - outbox claim under RCSI: READPAST WORKED, no fallback needed

The production statement of Doc/03 section 8.2 (`WITH (UPDLOCK, READPAST, READCOMMITTEDLOCK)`, no `ROWLOCK`, only due `PENDING`
rows, `UPDATE ... OUTPUT`) executes without error on SQL Server 2022 with RCSI ON (`OutboxClaimIT#productionClaimSqlExecutesUnderRcsi`).

- `#twoClaimersClaimDisjointSets_1000Iterations`: per iteration 8 due tasks, two claimers (batch 4) with overlapping candidate
  sets; **both transactions stay open until both have claimed** (a latch), so each holds UPDLOCKs while the other scans. If the
  second claimer blocked on the first one's locks the latch would time out (10 s) and fail the test. Result: 1,000/1,000
  iterations disjoint, no row claimed twice, and a third claimer afterwards collects exactly the remainder (no lost rows).
- `#claimerHoldingItsTransactionOpenDoesNotBlockTheOtherOne`: A claims 2 of 4 and holds its transaction; B (batch 10) returns the
  other 2 immediately (50 ms) while A is still open - READPAST skips, it does not wait.
- `#onlyDuePendingRowsAreClaimed`: not-due PENDING, IN_PROGRESS, DONE and DEAD rows are never claimed; claim order is oldest first.
- `#reaperIsTheOnlyLeaseRecovery_resetsExpiredAndKillsExhausted`: an expired lease is not claimable (claim is PENDING-only);
  the reaper returns it to PENDING with attempts preserved, moves exhausted rows to DEAD (`WORKER_ABANDONED`), leaves live leases.
- `#staleWorkerIsFenced_completionAffectsZeroRows`: after lease expiry + reaper + takeover by worker-2 (attempts = 2), worker-1's
  fenced completion updates 0 rows; worker-2's updates 1; a late duplicate completion updates 0.

Doc/04 section 11 item 4 and Doc/03 section 8.2 ("implementation verification pending") can therefore be closed with
"verified on SQL Server 2022 CU28, RCSI ON". The documented fallback (without READPAST) was not needed; no failing error text exists.
Implementation constraint discovered: `UPDATE ... OUTPUT` (no INTO) is illegal on a table with enabled triggers, so `outbox_task`
must never get triggers (commented in V008). The same constraint applies to `ml_assessment` (it has `TR_ml_assessment_guard`):
`MlAssessmentRepository.retry` therefore reads the new generation with a separate SELECT.

## D1 / SG-001 - revision lock (`RevisionLockIT`)

- `mlCompletionBlocksUntilTheDecisionCommits_andTheDecisionKeepsWhatItObserved`: the decision transaction takes
  `SELECT 1 FROM expense_revision WITH (UPDLOCK, READCOMMITTEDLOCK)` and pauses (fault-injected after the evidence read); the ML
  completion transaction started meanwhile is still blocked after 1.5 s and the ML row is still PENDING; after the decision commits
  the worker completes, strictly later. The decision row keeps the observed `mlStatus: PENDING`; the expense stays APPROVED; the later
  `ELEVATED` result is stored.
- `aReadWithoutTheLockHintsIsNotBlockedUnderRcsi_...`: a plain read of the same row returns immediately while the lock is held
  (shows why the hints are mandatory under RCSI).
- `reassessVsDecision_200Iterations_noDeadlock_oneActiveRow` and `retryVsDecision_200Iterations_noDeadlock_oneActiveRow`: lock
  order revision -> `ml_assessment` -> `expense` -> inserts, both transactions started together each iteration:
  **0 deadlock victims in 400 iterations** (SQL error 1205 counted explicitly); every iteration ends with exactly one decision,
  exactly one active ML row and both transactions committed. The interleaving varied (reassess run: decision first 114 / reassess
  first 86; retry run: decision first 103 / retry first 97), so both orders were exercised.

## C1 - bootstrap (`BootstrapConcurrencyIT`)

`sp_getapplock` (transaction owner, 10 s timeout) + `SELECT COUNT(*) ... WITH (READCOMMITTEDLOCK)` + insert + `PLATFORM_BOOTSTRAPPED`
audit row in one transaction. 20 concurrent attempts with *distinct* emails, repeated for 10 rounds: every round exactly 1 `CREATED`,
19 `CLOSED`, 0 `BUSY`, exactly one `is_platform_admin = 1` row and exactly one audit event. Control experiment (same writes, plain
check, no applock, barrier between check and insert): **both transactions insert an admin under RCSI** (2 rows), which is why the
applock is mandatory. A held applock yields `BUSY` after the real 10 s wait with nothing written.

## Duplicate applock (`DuplicateApplockIT`)

Two simultaneous identical submissions, 50 iterations: exactly one `NO_MATCH` and one `POSSIBLE_DUPLICATE`, and the flagged one is
always the later committer. Control without the applock (barrier between match query and insert): both report `NO_MATCH` under RCSI.
A different match key is granted immediately while another key is held; the same key is not.

## Defect found and fixed by these tests

`sp_getapplock` as the *first* statement of a transaction returned **-999** with mssql-jdbc: the driver opens transactions with
`IMPLICIT_TRANSACTIONS ON`, which only starts a transaction at the first qualifying statement, and `EXEC` of a procedure is not one
(`@@TRANCOUNT = 0`). The bootstrap and duplicate flows (both "applock first") would have returned `BOOTSTRAP_BUSY` /
`DUPLICATE_CHECK_BUSY` for every request. `Applock.tryExclusive` now asserts a Spring transaction is active and issues
`IF @@TRANCOUNT = 0 BEGIN TRANSACTION` before the call (a no-op when the transaction already exists). Doc/05 section 3.8 and Doc/06
section 11.6 should mention this driver behaviour.

## Reproduce

```bash
cd backend
./gradlew build                      # 21 unit tests
./gradlew integrationTest            # 34 integration/concurrency tests (needs Docker + the local SQL Server image)
python3 ../scripts/assert_gate_reports.py build/test-results/integrationTest
```

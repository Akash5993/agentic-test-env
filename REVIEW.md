# REVIEW

Decisions and their reasons, mutation checks, and AI mistakes caught in review.
This file is filled in as the project progresses.

## Decisions

### D-01 Duplicate-withdrawal rule (60 seconds) is a business decision

**Rule:** bank-api rejects a second withdrawal with the **same account and same amount
within 60 seconds** (409 DUPLICATE_WITHDRAWAL). SQL check C4 flags any such pair in the data.

**This is a business rule, not a technical truth.** Real customers can legitimately make
identical withdrawals close together, for example two £50 cash withdrawals at an ATM.
The rule is a simple stand-in for duplicate-submission protection, such as a double-click
or a client retry after a timeout.

**Trade-off accepted for this demo:**
- **Upside:** it is easy to test and easy to explain.
- **Downside:** it can block a genuine second withdrawal.

**What a production design would do instead:** use an idempotency key (`Idempotency-Key`
header), so the client marks retries explicitly and real repeat withdrawals are allowed.
The window and the rule itself would be agreed with the product owner and risk, not
chosen by engineering.

### D-02 Fresh start loads `app` from `golden` during init

See docs/DESIGN.md §14. Init and `/tdaas/reset` share `tdm.restore_app_from_golden()`.

### D-03 Declined loans are stored as a complete DECLINED row

The row is a full record with no balance change and no LOAN_CREDIT. It gives a realistic
audit trail. A timeout or connection error writes nothing.

### D-04 Test tags: destructive tests are separate

Tags are `smoke`, `sqlcheck`, `datalayer` (non-destructive: adds clones and reservations,
never removes data) and `destructive` (D3/D6, reset). The design originally tagged all
data-layer tests as destructive. Splitting them out means the agent can run 15 of 17
tests without an approval gate, and only reset needs a human.
`scripts/run-all.sh --non-destructive` is that mode.

### D-05 Reservations take turns (advisory lock) instead of SKIP LOCKED

See AI mistake 5. Serialising reservations costs milliseconds per call and is easy to
reason about. The primary key on `tdm.reservations` stays as the final guarantee.

## Mutation checks

Each mutation was applied to the app code, the image rebuilt, and the suite run. The
failing tests were recorded, the mutation reverted, and the suite run green again
(17/17, exit 0).

| Mutation | Expected to fail | Actually failed | Evidence |
|---|---|---|---|
| (a) `LoanService`: LOAN_CREDIT written for `amount × 1.1` | S2, C1, C2 | **S2, C1, C2** (12 others passed) | C1: account 347 balance 3823.89 ≠ history 4073.89. C2: loan 83 amount 2500.00, credited 2750.00 |
| (b) `TdaasService.cloneCustomer`: cloned loans keep the template's `customer_id` | D1, C3 | **D1, C3** (+ C1, C2 from (a)'s leftover data; see note) | D1: "loans of the clone" count wrong. C3: 21 × "loan customer differs from its account owner" |
| (c) `TdaasService.reset`: lock removed (optional) | D6 | **D6** | reset returned 200 while another operation held the lock |

Note on (b): C1 and C2 also failed during (b). That came from account 347 and loan 83,
the rows mutation (a) had written. `--non-destructive` never resets, so the bad data
survived. It's classified as **environment state, not a (b) effect**, and it shows the
SQL checks catch bad data left behind by an earlier run. A reset, followed by a full
run, was green.

Checks with no mutation got a negative control instead: C4 (planted duplicate
withdrawal, caught) and C5 (planted source surname, caught), both inside a rolled-back
transaction.

## AI mistakes caught in review

1. **Fresh-start ordering bug (caught by the reviewer in Phase 1).** The first runbook
   draft health-checked `GET /accounts/1` (step 2) before the reset that populated `app`
   (step 3). On a fresh volume, step 2 would always fail. Fixed by loading `app` from
   `golden` during first init (D-02).
2. **Credit-check timeout misclassified as 502 (caught by manual check in Phase 2).**
   The first version treated a call as a timeout only if it got a
   `ResourceAccessException` whose *direct* cause was `SocketTimeoutException`. With
   WireMock's `fixedDelayMilliseconds`, the read timeout fires while the body is being read,
   so Spring wraps it as "Error while extracting response" instead. Result: the client
   correctly gave up after 2.0 s and wrote nothing, but answered **502
   CREDIT_CHECK_UNAVAILABLE instead of 504 CREDIT_CHECK_TIMEOUT**. Fixed by searching
   the whole cause chain (`CreditCheckClient.isTimeout`). Re-tested: 504 in 2.1 s,
   loans/transactions/balance unchanged. Smoke test S4 asserts the 504 code, so a
   regression would be caught.
3. **Evidence query that couldn't fail (caught in Phase 3).** The first app-vs-golden
   content diff was written as `A EXCEPT B UNION ALL B EXCEPT A`. SQL evaluates that
   left to right, so the query could not detect differences: it reported 0 customer
   differences while an extra cloned customer existed. Fixed with parentheses, then
   proven both ways: dirty data showed 1/4/1/11 differences, and after reset 0/0/0/0.
   *Lesson: every "0 rows = pass" check needs a negative control.* The masking check
   now has one: a planted source value is caught.
4. **Test-harness race (caught in Phase 3).** The first concurrent-reservation script
   had 20 parallel curls appending to one file. Their output lines interleaved, so the
   analysis crashed. The app was fine; the database showed 50 + 50 distinct
   reservations. Fixed by giving each request its own output file.
5. **Reservation under contention returned nothing (genuine app bug, found by test D5).**
   The Phase 3 reserve SQL relied on `FOR UPDATE SKIP LOCKED` to keep concurrent
   reservers apart. Under READ COMMITTED it isn't enough. A reserver whose statement
   started before another reserver committed still sees those customers as free, and
   their row locks are already released, so it picks them. It then hits the primary key
   and `ON CONFLICT DO NOTHING` leaves it with **0 of 3** customers (409), with about 200
   free. Safety held (no double booking), but a valid run failed.
   - Phase 3's manual check (20 background curls) passed by luck of timing. D5 releases
     20 threads at the same instant and exposed the bug on its first run.
   - Fixed with a reserve-only advisory lock (D-05). D5 then passed 5/5 repeated runs.
   - The design's claim about SKIP LOCKED was removed.
6. **Design assertion that was wrong (D6).** DESIGN.md said concurrent resets should give
   "exactly one 200, others 409". That's not the real property: two resets that run one
   after the other both legitimately succeed, as Phase 3's 2 × 200 / 8 × 409 showed.
   - The test now holds the lock itself, asserts 409, releases it and asserts 200. That
     is deterministic.
   - Mutation (c) confirms it catches a missing lock.
7. **Test bug in D3.** `"a %1$s" + "b %1$s".formatted(t)` applies `formatted` only to the
   second string, so SQL with a literal `%1$s` was sent to Postgres. Caught on the first
   run (an error, not a false pass); fixed.
8. **Timing test that only passed as part of the suite (S4).** S4 asserts the timeout
   answer arrives in < 4 s. Inside `run-all` it passed. Run alone
   (`-Dtest='LoanSmokeTest#s4*'`), it failed at 4142 ms, with the correct 504: the
   first HTTP call in a fresh JVM includes REST Assured's start-up cost. It was found only
   because I checked the single-test command before writing it into CLAUDE.md. Fixed with
   a warm-up call before the timed request; 3/3 single runs and the full suite now pass.

Environment problem found in Phase 4 (not an AI mistake, but worth recording): the
Windows JVM sends its default time zone `Asia/Calcutta` when connecting over JDBC.
postgres:16 rejects that legacy alias, so all 5 smoke tests errored on connect. Fixed by
running the test JVM in UTC, which also makes local and CI runs identical.

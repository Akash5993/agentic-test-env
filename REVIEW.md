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

## Mutation checks

_(Phase 4)_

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

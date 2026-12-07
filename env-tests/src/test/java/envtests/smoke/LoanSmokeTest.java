package envtests.smoke;

import envtests.support.Db;
import envtests.support.Env;
import envtests.support.RunData;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * S2-S4: the three credit-check outcomes. Also tagged "rit": the same tests run against
 * the IBM RIT stub (1 TPS desktop limit -> set RIT_PAUSE_MS to space the calls out).
 */
@Tag("smoke")
@Tag("rit")
class LoanSmokeTest {

    private static final BigDecimal AMOUNT = new BigDecimal("2500.00");
    private final RunData run = RunData.load();

    @BeforeEach
    void paceForRit() throws InterruptedException {
        String pause = System.getenv("RIT_PAUSE_MS");
        if (pause != null) Thread.sleep(Long.parseLong(pause));
    }

    private Response applyForLoan(long accountId) {
        return given().baseUri(Env.BANK_URL).contentType(ContentType.JSON)
                .body(Map.of("accountId", accountId, "amount", AMOUNT, "termMonths", 24))
                .post("/loans");
    }

    @Test
    void s2_approved_loan_credits_account_with_matching_loan_credit() {
        long account = run.approve().accountId();
        try (Db db = Db.readOnly()) {
            BigDecimal before = db.balance(account);

            Response r = applyForLoan(account);

            assertThat(r.statusCode()).as(r.asString()).isEqualTo(201);
            assertThat(r.<String>path("status")).isEqualTo("APPROVED");
            long loanId = ((Number) r.path("loanId")).longValue();
            assertThat(db.balance(account)).isEqualByComparingTo(before.add(AMOUNT));
            assertThat(db.count("SELECT count(*) FROM app.loans WHERE loan_id = ? AND status = 'APPROVED' AND amount = ?",
                    loanId, AMOUNT)).isEqualTo(1);
            // exactly one LOAN_CREDIT, on the same account, for exactly the loan amount
            assertThat(db.count("""
                    SELECT count(*) FROM app.transactions
                    WHERE loan_id = ? AND account_id = ? AND txn_type = 'LOAN_CREDIT' AND amount = ?""",
                    loanId, account, AMOUNT)).isEqualTo(1);
        }
    }

    @Test
    void s3_declined_loan_records_declined_row_and_moves_no_money() {
        long account = run.decline().accountId();
        try (Db db = Db.readOnly()) {
            BigDecimal before = db.balance(account);

            Response r = applyForLoan(account);

            assertThat(r.statusCode()).as(r.asString()).isEqualTo(422);
            assertThat(r.<String>path("error")).isEqualTo("LOAN_DECLINED");
            long loanId = ((Number) r.path("loanId")).longValue();
            assertThat(db.count("SELECT count(*) FROM app.loans WHERE loan_id = ? AND status = 'DECLINED'", loanId))
                    .isEqualTo(1);
            assertThat(db.count("SELECT count(*) FROM app.transactions WHERE loan_id = ?", loanId)).isZero();
            assertThat(db.balance(account)).isEqualByComparingTo(before);
        }
    }

    @Test
    void s4_credit_check_timeout_gives_clear_error_and_writes_nothing() {
        long account = run.timeout().accountId();
        try (Db db = Db.readOnly()) {
            BigDecimal before = db.balance(account);
            long loansBefore = db.count("SELECT count(*) FROM app.loans WHERE account_id = ?", account);
            long txnsBefore = db.count("SELECT count(*) FROM app.transactions WHERE account_id = ?", account);

            // Warm-up call: when S4 runs alone, the first HTTP call in the JVM pays REST Assured's
            // start-up cost (measured 4.1 s total vs 4.0 s limit). Time only the loan call.
            given().baseUri(Env.BANK_URL).get("/accounts/{id}", account).then().statusCode(200);
            long start = System.nanoTime();
            Response r = applyForLoan(account);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;

            assertThat(r.statusCode()).as(r.asString()).isEqualTo(504);
            assertThat(r.<String>path("error")).isEqualTo("CREDIT_CHECK_TIMEOUT");
            // the client gave up near its 2 s timeout, not after the stub's 5 s delay
            assertThat(elapsedMs).isLessThan(4000);
            assertThat(db.count("SELECT count(*) FROM app.loans WHERE account_id = ?", account)).isEqualTo(loansBefore);
            assertThat(db.count("SELECT count(*) FROM app.transactions WHERE account_id = ?", account)).isEqualTo(txnsBefore);
            assertThat(db.balance(account)).isEqualByComparingTo(before);
        }
    }
}

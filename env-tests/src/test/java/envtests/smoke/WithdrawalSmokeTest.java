package envtests.smoke;

import envtests.support.Db;
import envtests.support.Env;
import envtests.support.RunData;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/** S1, S5: withdrawals on this run's reserved, freshly cloned account. */
@Tag("smoke")
class WithdrawalSmokeTest {

    private final RunData run = RunData.load();

    private Response withdraw(long accountId, String amount) {
        return given().baseUri(Env.BANK_URL).contentType(ContentType.JSON)
                .body(Map.of("amount", new BigDecimal(amount)))
                .post("/accounts/{id}/withdrawals", accountId);
    }

    @Test
    void s1_withdrawal_reduces_balance_and_records_one_transaction() {
        long account = run.approve().accountId();
        try (Db db = Db.readOnly()) {
            BigDecimal before = db.balance(account);

            Response r = withdraw(account, "25.10");

            assertThat(r.statusCode()).as(r.asString()).isEqualTo(201);
            BigDecimal expected = before.subtract(new BigDecimal("25.10"));
            assertThat(new BigDecimal(r.path("balance").toString())).isEqualByComparingTo(expected);
            assertThat(db.balance(account)).isEqualByComparingTo(expected);
            long txnId = ((Number) r.path("transactionId")).longValue();
            assertThat(db.count("""
                    SELECT count(*) FROM app.transactions
                    WHERE txn_id = ? AND account_id = ? AND txn_type = 'WITHDRAWAL' AND amount = 25.10""",
                    txnId, account)).isEqualTo(1);
        }
    }

    @Test
    void s5_identical_withdrawal_within_60_seconds_is_rejected() {
        long account = run.approve().accountId();
        try (Db db = Db.readOnly()) {
            assertThat(withdraw(account, "7.77").statusCode()).isEqualTo(201);
            BigDecimal afterFirst = db.balance(account);

            Response second = withdraw(account, "7.77");

            assertThat(second.statusCode()).as(second.asString()).isEqualTo(409);
            assertThat(second.<String>path("error")).isEqualTo("DUPLICATE_WITHDRAWAL");
            assertThat(db.balance(account)).isEqualByComparingTo(afterFirst);
            assertThat(db.count("""
                    SELECT count(*) FROM app.transactions
                    WHERE account_id = ? AND txn_type = 'WITHDRAWAL' AND amount = 7.77""", account)).isEqualTo(1);
        }
    }
}

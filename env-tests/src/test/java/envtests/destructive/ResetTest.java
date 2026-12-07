package envtests.destructive;

import envtests.support.Db;
import envtests.support.Tdaas;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * D3, D6: reset. DESTRUCTIVE: overwrites the shared app data and removes every run's
 * clones and reservations. Tagged "destructive" so it only runs when asked for
 * (and, for the agent, only after human approval).
 */
@Tag("destructive")
class ResetTest {

    private static final List<String> TABLES = List.of("customers", "accounts", "loans", "transactions");
    /** Same key as TdaasService.TDAAS_LOCK. */
    private static final long TDAAS_LOCK = 4_242_001L;

    /** Rows that differ between app and golden, in either direction. */
    private static long differences(Db db, String table) {
        String sql = "SELECT count(*) FROM ((SELECT * FROM app.%1$s EXCEPT SELECT * FROM golden.%1$s) "
                + "UNION ALL (SELECT * FROM golden.%1$s EXCEPT SELECT * FROM app.%1$s)) d";
        return db.count(sql.formatted(table));
    }

    @Test
    void d3_reset_restores_the_exact_golden_copy() {
        try (Db db = Db.readOnly()) {
            // Make the data dirty: a clone (new rows) and a withdrawal (changed row).
            assertThat(Tdaas.cloneCustomer(1).statusCode()).isEqualTo(201);
            assertThat(given().baseUri(envtests.support.Env.BANK_URL).contentType(ContentType.JSON)
                    .body(Map.of("amount", 1.23)).post("/accounts/5/withdrawals").statusCode()).isEqualTo(201);
            assertThat(TABLES.stream().mapToLong(t -> differences(db, t)).sum()).as("data is dirty").isPositive();

            Response r = Tdaas.reset();

            assertThat(r.statusCode()).as(r.asString()).isEqualTo(200);
            for (String table : TABLES) {
                long golden = db.count("SELECT count(*) FROM golden." + table);
                assertThat(((Number) r.path(table)).longValue()).as("reported " + table).isEqualTo(golden);
                assertThat(db.count("SELECT count(*) FROM app." + table)).as("app." + table).isEqualTo(golden);
                assertThat(differences(db, table)).as("rows differing in " + table).isZero();
            }
            assertThat(db.count("SELECT count(*) FROM ((SELECT * FROM tdm.credit_scenarios EXCEPT SELECT * FROM golden.credit_scenarios) "
                    + "UNION ALL (SELECT * FROM golden.credit_scenarios EXCEPT SELECT * FROM tdm.credit_scenarios)) d")).isZero();
            assertThat(db.count("SELECT count(*) FROM tdm.reservations")).isZero();
        }
    }

    @Test
    void d6_reset_is_refused_while_another_tdaas_operation_holds_the_lock() {
        try (Db owner = Db.owner()) {
            // Act like a clone in progress: hold the TDaaS lock in shared mode.
            owner.rows("SELECT 1 FROM pg_advisory_lock_shared(?)", TDAAS_LOCK);
            Response blocked = Tdaas.reset();
            owner.rows("SELECT 1 FROM pg_advisory_unlock_shared(?)", TDAAS_LOCK);

            assertThat(blocked.statusCode()).as(blocked.asString()).isEqualTo(409);
            assertThat(blocked.<String>path("error")).isEqualTo("RESET_IN_PROGRESS");
            assertThat(Tdaas.reset().statusCode()).as("after the lock is released").isEqualTo(200);
        }
    }
}

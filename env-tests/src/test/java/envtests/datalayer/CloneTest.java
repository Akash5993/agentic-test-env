package envtests.datalayer;

import envtests.support.Db;
import envtests.support.Tdaas;
import io.restassured.response.Response;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** D1, D2: clone keeps referential integrity, points at the NEW customer, and gets a unique SSN. */
@Tag("datalayer")
class CloneTest {

    /** A golden (non-clone) customer that has an APPROVED loan, so the LOAN_CREDIT remap is exercised. */
    private static long templateWithApprovedLoan(Db db) {
        return db.count("""
                SELECT min(l.customer_id) FROM app.loans l JOIN app.customers c USING (customer_id)
                WHERE l.status = 'APPROVED' AND c.ssn NOT LIKE '99%'""");
    }

    @Test
    void d1_clone_keeps_referential_integrity_and_points_to_the_new_customer() {
        try (Db db = Db.readOnly()) {
            long template = templateWithApprovedLoan(db);

            Response r = Tdaas.cloneCustomer(template);

            assertThat(r.statusCode()).as(r.asString()).isEqualTo(201);
            long clone = ((Number) r.path("customerId")).longValue();
            Map<String, Integer> loanIds = r.path("loanIds");
            assertThat(clone).isNotEqualTo(template);

            // Same shape as the template.
            for (String table : List.of("accounts", "loans")) {
                String sql = "SELECT count(*) FROM app." + table + " WHERE customer_id = ?";
                assertThat(db.count(sql, clone)).as(table + " of the clone").isEqualTo(db.count(sql, template));
            }
            String txnSql = "SELECT count(*) FROM app.transactions t JOIN app.accounts a USING (account_id) WHERE a.customer_id = ?";
            assertThat(db.count(txnSql, clone)).as("transactions of the clone").isEqualTo(db.count(txnSql, template));

            // Every new loan belongs to the NEW customer (not the template) ...
            for (Integer newLoan : loanIds.values()) {
                assertThat(db.count("SELECT customer_id FROM app.loans WHERE loan_id = ?", newLoan))
                        .as("customer_id of cloned loan " + newLoan).isEqualTo(clone);
            }
            // ... and sits on one of the NEW customer's accounts.
            assertThat(db.count("""
                    SELECT count(*) FROM app.loans l JOIN app.accounts a ON a.account_id = l.account_id
                    WHERE l.customer_id = ? AND a.customer_id <> ?""", clone, clone)).isZero();
            // Every LOAN_CREDIT on the clone's accounts points to one of the clone's loans.
            assertThat(db.count("""
                    SELECT count(*) FROM app.transactions t JOIN app.accounts a ON a.account_id = t.account_id
                    WHERE a.customer_id = ? AND t.loan_id IS NOT NULL
                      AND t.loan_id NOT IN (SELECT loan_id FROM app.loans WHERE customer_id = ?)""", clone, clone)).isZero();
            assertThat(db.count("""
                    SELECT count(*) FROM app.transactions t JOIN app.accounts a ON a.account_id = t.account_id
                    WHERE a.customer_id = ? AND t.txn_type = 'LOAN_CREDIT'""", clone)).as("LOAN_CREDITs copied").isPositive();
            // The stub will answer the clone's SSN the same way as the template's.
            assertThat(db.rows("""
                    SELECT s.decision, s.delay_ms FROM tdm.credit_scenarios s JOIN app.customers c USING (ssn)
                    WHERE c.customer_id = ?""", clone))
                    .isEqualTo(db.rows("""
                    SELECT s.decision, s.delay_ms FROM tdm.credit_scenarios s JOIN app.customers c USING (ssn)
                    WHERE c.customer_id = ?""", template));
        }
    }

    @Test
    void d2_cloned_ssns_are_unique_and_in_the_clone_range() {
        long template;
        try (Db db = Db.readOnly()) {
            template = templateWithApprovedLoan(db);
        }
        List<String> ssns = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Response r = Tdaas.cloneCustomer(template);
            assertThat(r.statusCode()).as(r.asString()).isEqualTo(201);
            ssns.add(r.path("ssn"));
        }

        assertThat(new HashSet<>(ssns)).hasSize(20);
        assertThat(ssns).allMatch(s -> s.matches("^99\\d-\\d{2}-\\d{4}$"), "clone SSN range 990-999");
        try (Db db = Db.readOnly()) {
            assertThat(db.count("SELECT count(*) FROM app.customers WHERE ssn = ANY (?)",
                    (Object) ssns.toArray(String[]::new))).isEqualTo(20);
        }
    }
}

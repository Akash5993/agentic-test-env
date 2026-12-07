package com.example.bank.tdaas;

import com.example.bank.error.ApiException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@ConditionalOnProperty(name = "tdaas.enabled", havingValue = "true")
public class TdaasService {

    /**
     * One advisory lock key for all TDaaS operations:
     * reset takes it EXCLUSIVE (try, never waits); clone and reserve take it SHARED.
     * So a reset can't run halfway through a clone, and two resets can't overlap.
     */
    static final long TDAAS_LOCK = 4_242_001L;

    /**
     * Reservations take turns (exclusive among reservers only; each takes milliseconds).
     * Without this, a reserver whose statement started before another reserver committed
     * still sees those customers as free, collides on the primary key and gets nothing
     * (found by test D5; see REVIEW.md).
     */
    static final long RESERVE_LOCK = 4_242_002L;

    private final JdbcTemplate jdbc;

    public TdaasService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record CloneResult(String ssn, long customerId, long templateCustomerId,
                              Map<Long, Long> accountIds, Map<Long, Long> loanIds, int transactionCount) {}

    public record Reservation(String runId, List<Long> customerIds, OffsetDateTime expiresAt) {}

    // ---------------------------------------------------------------- reset

    @Transactional
    public Map<String, Long> reset() {
        Boolean locked = jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, TDAAS_LOCK);
        if (!Boolean.TRUE.equals(locked)) {
            throw new ApiException(HttpStatus.CONFLICT, "RESET_IN_PROGRESS",
                    "Another reset, clone or reservation is running; try again shortly");
        }
        Map<String, Long> counts = new LinkedHashMap<>();
        jdbc.query("SELECT table_name, row_count FROM tdm.restore_app_from_golden()",
                rs -> { counts.put(rs.getString(1), rs.getLong(2)); });
        return counts;
    }

    // ---------------------------------------------------------------- clone

    /**
     * Copies a template customer with all accounts, loans and transactions under a new SSN,
     * in one transaction. New IDs are pre-allocated with nextval() into temporary ID-map
     * tables (old_id -> new_id); every foreign key is then rewritten by joining through a map.
     */
    @Transactional
    public CloneResult cloneCustomer(long templateId) {
        lockShared();
        String ssn = nextCloneSsn();

        List<Long> created = jdbc.queryForList("""
                INSERT INTO app.customers (ssn, first_name, last_name, address_line, city, postcode, date_of_birth)
                SELECT ?, first_name, last_name, address_line, city, postcode, date_of_birth
                FROM app.customers WHERE customer_id = ?
                RETURNING customer_id""", Long.class, ssn, templateId);
        if (created.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "Template customer " + templateId + " not found");
        }
        long newId = created.get(0);

        // ID maps: one row per template row, with its new ID already allocated.
        jdbc.execute("CREATE TEMP TABLE account_map (old_id BIGINT PRIMARY KEY, new_id BIGINT NOT NULL) ON COMMIT DROP");
        jdbc.execute("CREATE TEMP TABLE loan_map    (old_id BIGINT PRIMARY KEY, new_id BIGINT NOT NULL) ON COMMIT DROP");
        jdbc.update("""
                INSERT INTO account_map
                SELECT account_id, nextval(pg_get_serial_sequence('app.accounts', 'account_id'))
                FROM app.accounts WHERE customer_id = ? ORDER BY account_id""", templateId);
        jdbc.update("""
                INSERT INTO loan_map
                SELECT loan_id, nextval(pg_get_serial_sequence('app.loans', 'loan_id'))
                FROM app.loans WHERE customer_id = ? ORDER BY loan_id""", templateId);

        // Parents first: accounts, then loans (need new accounts), then transactions (need both).
        jdbc.update("""
                INSERT INTO app.accounts (account_id, customer_id, account_type, balance)
                SELECT am.new_id, ?, a.account_type, a.balance
                FROM app.accounts a JOIN account_map am ON am.old_id = a.account_id""", newId);
        jdbc.update("""
                INSERT INTO app.loans (loan_id, customer_id, account_id, amount, term_months,
                                       status, credit_reference, created_at)
                SELECT lm.new_id, ?, am.new_id, l.amount, l.term_months, l.status, l.credit_reference, l.created_at
                FROM app.loans l
                JOIN loan_map lm    ON lm.old_id = l.loan_id
                JOIN account_map am ON am.old_id = l.account_id""", newId);
        int txns = jdbc.update("""
                INSERT INTO app.transactions (account_id, loan_id, txn_type, amount, created_at)
                SELECT am.new_id, lm.new_id, t.txn_type, t.amount, t.created_at
                FROM app.transactions t
                JOIN account_map am  ON am.old_id = t.account_id
                LEFT JOIN loan_map lm ON lm.old_id = t.loan_id""");

        // The stub must answer for the new SSN the same way it answers for the template.
        jdbc.update("""
                INSERT INTO tdm.credit_scenarios (ssn, decision, delay_ms)
                SELECT ?, s.decision, s.delay_ms
                FROM tdm.credit_scenarios s JOIN app.customers c ON c.ssn = s.ssn
                WHERE c.customer_id = ?""", ssn, templateId);

        return new CloneResult(ssn, newId, templateId,
                readMap("account_map"), readMap("loan_map"), txns);
    }

    /**
     * Clone SSNs: area 990-999 (masked golden SSNs use 900-989, so they never collide),
     * numbered from tdm.clone_ssn_seq: 990-01-0001, 990-01-0002, ...
     */
    private String nextCloneSsn() {
        long n = jdbc.queryForObject("SELECT nextval('tdm.clone_ssn_seq')", Long.class) - 1;
        long area = 990 + n / (99 * 9999);
        if (area > 999) {
            throw new ApiException(HttpStatus.CONFLICT, "CLONE_SSN_EXHAUSTED", "No clone SSNs left; reset the data");
        }
        return String.format("%d-%02d-%04d", area, 1 + (n / 9999) % 99, 1 + n % 9999);
    }

    private Map<Long, Long> readMap(String table) {
        Map<Long, Long> map = new LinkedHashMap<>();
        jdbc.query("SELECT old_id, new_id FROM " + table + " ORDER BY old_id",
                rs -> { map.put(rs.getLong(1), rs.getLong(2)); });
        return map;
    }

    // ---------------------------------------------------------------- reserve / release

    /**
     * Reserve customers for a test run, so parallel runs never use the same customer.
     * Reservers take turns (RESERVE_LOCK), so each one sees every committed reservation;
     * the primary key on tdm.reservations.customer_id is the final guarantee.
     */
    @Transactional
    public Reservation reserve(String runId, Integer count, List<Long> customerIds) {
        boolean byIds = customerIds != null && !customerIds.isEmpty();
        if (byIds == (count != null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Give either count or customerIds, not both");
        }
        lockShared();
        jdbc.queryForList("SELECT pg_advisory_xact_lock(?)", RESERVE_LOCK);    // wait for our turn
        jdbc.update("DELETE FROM tdm.reservations WHERE expires_at < now()");   // expired runs free their customers

        List<Long> reserved;
        if (byIds) {
            try {
                for (Long id : customerIds) {
                    jdbc.update("INSERT INTO tdm.reservations (customer_id, run_id) VALUES (?, ?)", id, runId);
                }
            } catch (DuplicateKeyException e) {
                throw new ApiException(HttpStatus.CONFLICT, "CUSTOMER_ALREADY_RESERVED",
                        "At least one customer is reserved by another run; nothing was reserved");
            } catch (DataIntegrityViolationException e) {
                throw new ApiException(HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND",
                        "At least one customer does not exist; nothing was reserved");
            }
            reserved = customerIds;
        } else {
            reserved = jdbc.queryForList("""
                    WITH picked AS (
                        SELECT c.customer_id FROM app.customers c
                        WHERE NOT EXISTS (SELECT 1 FROM tdm.reservations r WHERE r.customer_id = c.customer_id)
                        ORDER BY c.customer_id
                        LIMIT ?)
                    INSERT INTO tdm.reservations (customer_id, run_id)
                    SELECT customer_id, ? FROM picked
                    ON CONFLICT (customer_id) DO NOTHING
                    RETURNING customer_id""", Long.class, count, runId);
            if (reserved.size() < count) {   // rolls back: all or nothing
                throw new ApiException(HttpStatus.CONFLICT, "NOT_ENOUGH_FREE_CUSTOMERS",
                        "Only " + reserved.size() + " of " + count + " customers were free; nothing was reserved, retry");
            }
        }
        OffsetDateTime expires = jdbc.queryForObject(
                "SELECT max(expires_at) FROM tdm.reservations WHERE run_id = ?", OffsetDateTime.class, runId);
        return new Reservation(runId, reserved, expires);
    }

    @Transactional
    public int release(String runId) {
        return jdbc.update("DELETE FROM tdm.reservations WHERE run_id = ?", runId);
    }

    private void lockShared() {
        jdbc.queryForList("SELECT pg_advisory_xact_lock_shared(?)", TDAAS_LOCK);
    }
}

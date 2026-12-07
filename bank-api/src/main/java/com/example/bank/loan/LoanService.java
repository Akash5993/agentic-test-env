package com.example.bank.loan;

import com.example.bank.error.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

@Service
public class LoanService {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final CreditCheckClient creditCheck;

    public LoanService(JdbcTemplate jdbc, TransactionTemplate tx, CreditCheckClient creditCheck) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.creditCheck = creditCheck;
    }

    public record LoanResult(long loanId, String status, long accountId, BigDecimal amount,
                             BigDecimal balance, String creditReference) {}

    private record Borrower(long customerId, String ssn) {}

    /**
     * 1. Read the borrower (no transaction yet).
     * 2. Call the credit check OUTSIDE any DB transaction: a slow or failed downstream
     *    never holds DB locks, and a timeout/error leaves nothing written.
     * 3. DECLINED: one insert of a complete DECLINED loan row, no balance change.
     * 4. APPROVED: loan + balance + LOAN_CREDIT in ONE transaction (all or nothing).
     */
    public LoanResult apply(long accountId, BigDecimal amount, int termMonths) {
        Borrower borrower = findBorrower(accountId);
        CreditCheckClient.CreditCheckResponse decision = creditCheck.check(borrower.ssn(), amount);

        if (decision.declined()) {
            Long loanId = insertLoan(borrower, accountId, amount, termMonths, "DECLINED", decision.reference());
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "LOAN_DECLINED",
                    "Credit check declined the loan", Map.of("loanId", loanId));
        }

        return tx.execute(status -> {
            Long loanId = insertLoan(borrower, accountId, amount, termMonths, "APPROVED", decision.reference());
            BigDecimal balance = jdbc.queryForObject(
                    "UPDATE app.accounts SET balance = balance + ? WHERE account_id = ? RETURNING balance",
                    BigDecimal.class, amount, accountId);
            jdbc.update("INSERT INTO app.transactions (account_id, loan_id, txn_type, amount) VALUES (?, ?, 'LOAN_CREDIT', ?)",
                    accountId, loanId, amount);
            return new LoanResult(loanId, "APPROVED", accountId, amount, balance, decision.reference());
        });
    }

    private Borrower findBorrower(long accountId) {
        List<Borrower> rows = jdbc.query("""
                SELECT c.customer_id, c.ssn FROM app.accounts a
                JOIN app.customers c ON c.customer_id = a.customer_id
                WHERE a.account_id = ?""",
                (rs, i) -> new Borrower(rs.getLong(1), rs.getString(2)), accountId);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "Account " + accountId + " not found");
        }
        return rows.get(0);
    }

    private Long insertLoan(Borrower b, long accountId, BigDecimal amount, int termMonths,
                            String status, String reference) {
        return jdbc.queryForObject("""
                INSERT INTO app.loans (customer_id, account_id, amount, term_months, status, credit_reference)
                VALUES (?, ?, ?, ?, ?, ?) RETURNING loan_id""",
                Long.class, b.customerId(), accountId, amount, termMonths, status, reference);
    }
}

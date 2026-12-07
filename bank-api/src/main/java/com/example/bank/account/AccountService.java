package com.example.bank.account;

import com.example.bank.error.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

@Service
public class AccountService {

    /**
     * Business decision (see REVIEW.md D-01): a second withdrawal of the same amount
     * from the same account within this window is treated as a duplicate submission.
     */
    static final int DUPLICATE_WINDOW_SECONDS = 60;

    private final JdbcTemplate jdbc;

    public AccountService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Account(long accountId, long customerId, String accountType, BigDecimal balance) {}

    public record WithdrawalResult(long transactionId, long accountId, BigDecimal amount, BigDecimal balance) {}

    public Account find(long accountId) {
        List<Account> rows = jdbc.query(
                "SELECT account_id, customer_id, account_type, balance FROM app.accounts WHERE account_id = ?",
                (rs, i) -> new Account(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getBigDecimal(4)),
                accountId);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "Account " + accountId + " not found");
        }
        return rows.get(0);
    }

    @Transactional
    public WithdrawalResult withdraw(long accountId, BigDecimal amount) {
        // Lock the account row: concurrent withdrawals on one account run one at a time,
        // so the balance check and the duplicate check can't race.
        List<BigDecimal> balance = jdbc.queryForList(
                "SELECT balance FROM app.accounts WHERE account_id = ? FOR UPDATE", BigDecimal.class, accountId);
        if (balance.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "Account " + accountId + " not found");
        }

        Integer duplicates = jdbc.queryForObject("""
                SELECT count(*) FROM app.transactions
                WHERE account_id = ? AND txn_type = 'WITHDRAWAL' AND amount = ?
                  AND created_at > now() - make_interval(secs => ?)""",
                Integer.class, accountId, amount, DUPLICATE_WINDOW_SECONDS);
        if (duplicates != null && duplicates > 0) {
            throw new ApiException(HttpStatus.CONFLICT, "DUPLICATE_WITHDRAWAL",
                    "Same amount withdrawn from this account within the last " + DUPLICATE_WINDOW_SECONDS + " seconds");
        }

        if (balance.get(0).compareTo(amount) < 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INSUFFICIENT_FUNDS",
                    "Balance is lower than the withdrawal amount");
        }

        BigDecimal newBalance = jdbc.queryForObject(
                "UPDATE app.accounts SET balance = balance - ? WHERE account_id = ? RETURNING balance",
                BigDecimal.class, amount, accountId);
        Long txnId = jdbc.queryForObject(
                "INSERT INTO app.transactions (account_id, txn_type, amount) VALUES (?, 'WITHDRAWAL', ?) RETURNING txn_id",
                Long.class, accountId, amount);
        return new WithdrawalResult(txnId, accountId, amount, newBalance);
    }
}

package envtests.support;

import java.math.BigDecimal;
import java.sql.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Tiny JDBC helper. Db.readOnly() for normal checks, Db.owner() only when source is needed. */
public final class Db implements AutoCloseable {

    private final Connection connection;

    private Db(String user, String password) {
        try {
            this.connection = DriverManager.getConnection(Env.DB_URL, user, password);
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot connect to " + Env.DB_URL + " as " + user, e);
        }
    }

    public static Db readOnly() { return new Db(Env.RO_USER, Env.RO_PASSWORD); }

    public static Db owner() { return new Db(Env.OWNER_USER, Env.OWNER_PASSWORD); }

    public List<Map<String, Object>> rows(String sql, Object... params) {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
            List<Map<String, Object>> result = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData md = rs.getMetaData();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int c = 1; c <= md.getColumnCount(); c++) row.put(md.getColumnLabel(c), rs.getObject(c));
                    result.add(row);
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("SQL failed: " + sql, e);
        }
    }

    public Object value(String sql, Object... params) {
        List<Map<String, Object>> rows = rows(sql, params);
        if (rows.size() != 1) throw new IllegalStateException("Expected 1 row, got " + rows.size() + ": " + sql);
        return rows.get(0).values().iterator().next();
    }

    public long count(String sql, Object... params) {
        return ((Number) value(sql, params)).longValue();
    }

    public BigDecimal balance(long accountId) {
        return (BigDecimal) value("SELECT balance FROM app.accounts WHERE account_id = ?", accountId);
    }

    @Override
    public void close() {
        try { connection.close(); } catch (SQLException ignored) { }
    }
}

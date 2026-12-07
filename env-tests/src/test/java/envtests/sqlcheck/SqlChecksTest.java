package envtests.sqlcheck;

import envtests.support.Db;
import envtests.support.Env;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * C1-C5: runs every db/checks/*.sql file. Each check returns the rows that VIOLATE the
 * rule, so a pass is zero rows; on failure the offending rows are printed.
 * The first line "-- run-as: <role>" picks the DB role (least privilege by default).
 */
@Tag("sqlcheck")
class SqlChecksTest {

    static Stream<Path> checks() throws IOException {
        return Files.list(Env.REPO_ROOT.resolve("db/checks"))
                .filter(p -> p.toString().endsWith(".sql"))
                .sorted();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("checks")
    void check_returns_no_rows(Path file) throws IOException {
        String sql = Files.readString(file).trim().replaceAll(";\\s*$", "");
        boolean needsOwner = sql.startsWith("-- run-as: tdm_owner");

        try (Db db = needsOwner ? Db.owner() : Db.readOnly()) {
            List<Map<String, Object>> violations = db.rows(sql);
            assertThat(violations)
                    .as("%s found %d violation(s), first ones: %s", file.getFileName(), violations.size(),
                            violations.subList(0, Math.min(5, violations.size())))
                    .isEmpty();
        }
    }
}

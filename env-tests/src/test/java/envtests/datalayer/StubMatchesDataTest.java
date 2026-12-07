package envtests.datalayer;

import envtests.support.Db;
import envtests.support.Env;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * D7: the stub's answer always matches the database. Every row of the exported
 * stubs/credit-scenarios.csv must (a) equal tdm.credit_scenarios and (b) be what the live
 * stub answers, including the delay. Run BEFORE any reset (a reset removes the run's clones).
 */
@Tag("datalayer")
class StubMatchesDataTest {

    record Row(String ssn, String decision, int delayMs) {}

    @Test
    void d7_csv_database_and_live_stub_agree_for_every_ssn() throws Exception {
        List<String> lines = Files.readAllLines(Env.REPO_ROOT.resolve("stubs/credit-scenarios.csv"));
        assertThat(lines.get(0)).isEqualTo("ssn,decision,delayMs");
        List<Row> csv = lines.stream().skip(1).map(l -> l.split(","))
                .map(f -> new Row(f[0], f[1], Integer.parseInt(f[2]))).toList();

        // (a) CSV == database
        try (Db db = Db.readOnly()) {
            for (Row row : csv) {
                assertThat(db.rows("SELECT decision, delay_ms FROM tdm.credit_scenarios WHERE ssn = ?", row.ssn()))
                        .as("database scenario for " + row.ssn())
                        .containsExactly(Map.of("decision", row.decision(), "delay_ms", row.delayMs()));
            }
        }

        // (b) CSV == live stub (all calls in flight at once, so 5-second delays overlap)
        HttpClient http = HttpClient.newHttpClient();
        Map<Row, CompletableFuture<String>> calls = new LinkedHashMap<>();
        Map<Row, Long> started = new HashMap<>();
        for (Row row : csv) {
            HttpRequest req = HttpRequest.newBuilder(URI.create(Env.STUB_URL + "/credit-checks"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofMillis(row.delayMs() + 10_000))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"ssn\":\"" + row.ssn() + "\",\"amount\":1000}"))
                    .build();
            started.put(row, System.nanoTime());
            calls.put(row, http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                    .thenApply(resp -> resp.statusCode() + " " + resp.body()));
        }
        List<String> mismatches = new ArrayList<>();
        for (var call : calls.entrySet()) {
            Row row = call.getKey();
            String answer = call.getValue().join();
            long elapsedMs = (System.nanoTime() - started.get(row)) / 1_000_000;
            if (!answer.startsWith("200 ") || !answer.contains("\"decision\":\"" + row.decision() + "\"")) {
                mismatches.add(row + " -> " + answer);
            } else if (elapsedMs < row.delayMs()) {
                mismatches.add(row + " answered after only " + elapsedMs + " ms");
            }
        }
        assertThat(mismatches).as("stub answers that differ from the data").isEmpty();
        assertThat(csv).hasSizeGreaterThan(200);
    }
}

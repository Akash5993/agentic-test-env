package envtests.support;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;

/**
 * The customers prepared for THIS test run by scripts/prepare-run.sh: freshly cloned
 * from templates, reserved under runId, and present in the generated stubs.
 */
public record RunData(String runId, Customer approve, Customer decline, Customer timeout) {

    public record Customer(long customerId, long accountId, String ssn, long templateCustomerId) {}

    public static RunData load() {
        if (!Files.exists(Env.RUN_DATA)) {
            throw new IllegalStateException("No run data at " + Env.RUN_DATA
                    + ". Run scripts/prepare-run.sh first (it clones, reserves and generates stubs).");
        }
        try {
            return new ObjectMapper().readValue(Env.RUN_DATA.toFile(), RunData.class);
        } catch (IOException e) {
            throw new IllegalStateException("Unreadable run data " + Env.RUN_DATA, e);
        }
    }
}

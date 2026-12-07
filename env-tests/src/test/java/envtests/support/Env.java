package envtests.support;

import java.nio.file.Path;

/** Where the environment under test lives. Every value can be overridden by an env var. */
public final class Env {

    private Env() {}

    public static final String BANK_URL = get("BANK_URL", "http://localhost:8080");
    public static final String STUB_URL = get("STUB_URL", "http://localhost:8081");
    public static final String DB_URL = get("DB_URL", "jdbc:postgresql://localhost:5433/bank");

    /** Read-only role: used for every check that doesn't need the unmasked source schema. */
    public static final String RO_USER = "agent_ro";
    public static final String RO_PASSWORD = get("AGENT_RO_PASSWORD", "agent_ro_local");

    /** Owner role: only for checks that must compare against source (masking). */
    public static final String OWNER_USER = "tdm_owner";
    public static final String OWNER_PASSWORD = get("TDM_OWNER_PASSWORD", "tdm_owner_local");

    public static final String MASK_KEY = get("MASK_KEY", "demo-mask-key-not-a-secret");

    /** Tests run with the env-tests module as working directory. */
    public static final Path REPO_ROOT = Path.of("..").toAbsolutePath().normalize();
    public static final Path RUN_DATA = Path.of(get("RUN_DATA", REPO_ROOT.resolve("target/run-data.json").toString()));

    private static String get(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}

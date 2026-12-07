package envtests.support;

import io.restassured.http.ContentType;
import io.restassured.response.Response;

import java.util.Map;

import static io.restassured.RestAssured.given;

/** Calls to the TDaaS endpoints of bank-api. */
public final class Tdaas {

    private Tdaas() {}

    public static Response cloneCustomer(long templateCustomerId) {
        return post("/tdaas/clone", Map.of("templateCustomerId", templateCustomerId));
    }

    public static Response reserve(String runId, int count) {
        return post("/tdaas/reserve", Map.of("runId", runId, "count", count));
    }

    public static Response release(String runId) {
        return post("/tdaas/release", Map.of("runId", runId));
    }

    public static Response reset() {
        return given().baseUri(Env.BANK_URL).post("/tdaas/reset");
    }

    private static Response post(String path, Object body) {
        return given().baseUri(Env.BANK_URL).contentType(ContentType.JSON).body(body).post(path);
    }
}

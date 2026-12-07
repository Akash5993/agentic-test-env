package com.example.bank.loan;

import com.example.bank.error.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.math.BigDecimal;
import java.net.SocketTimeoutException;

/**
 * Calls the external credit-check service. The base URL and timeout come from
 * environment variables, so it can point at WireMock or an IBM RIT stub unchanged.
 */
@Component
public class CreditCheckClient {

    private static final Logger log = LoggerFactory.getLogger(CreditCheckClient.class);

    private final RestClient http;

    public CreditCheckClient(@Value("${credit-check.base-url}") String baseUrl,
                             @Value("${credit-check.timeout-ms}") int timeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(timeoutMs);
        factory.setReadTimeout(timeoutMs);
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        log.info("Credit check target: {} (timeout {} ms)", baseUrl, timeoutMs);
    }

    record CreditCheckRequest(String ssn, BigDecimal amount) {}

    public record CreditCheckResponse(String ssn, String decision, Integer score, String reference) {
        boolean approved() { return "APPROVED".equals(decision); }
        boolean declined() { return "DECLINED".equals(decision); }
    }

    public CreditCheckResponse check(String ssn, BigDecimal amount) {
        CreditCheckResponse response;
        try {
            response = http.post().uri("/credit-checks")
                    .body(new CreditCheckRequest(ssn, amount))
                    .retrieve()
                    .body(CreditCheckResponse.class);
        } catch (RestClientException e) {   // I/O error, timeout, non-2xx or unreadable body
            if (isTimeout(e)) {
                throw new ApiException(HttpStatus.GATEWAY_TIMEOUT, "CREDIT_CHECK_TIMEOUT",
                        "Credit check did not answer in time; no loan was created");
            }
            throw unavailable(e);
        }
        if (response == null || !(response.approved() || response.declined())) {
            throw unavailable(new IllegalStateException("Unexpected credit-check response: " + response));
        }
        return response;
    }

    /**
     * The timeout can surface in two places: waiting for headers (ResourceAccessException)
     * or while reading the body ("Error while extracting response"). Look through the whole chain.
     */
    private static boolean isTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SocketTimeoutException) return true;
        }
        return false;
    }

    private ApiException unavailable(Exception cause) {
        log.warn("Credit check failed: {}", cause.getMessage());
        return new ApiException(HttpStatus.BAD_GATEWAY, "CREDIT_CHECK_UNAVAILABLE",
                "Credit check service failed; no loan was created");
    }
}

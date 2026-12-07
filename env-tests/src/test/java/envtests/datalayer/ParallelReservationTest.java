package envtests.datalayer;

import envtests.support.Tdaas;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

/** D5: two test runs reserving at the same time never get the same customer. */
@Tag("datalayer")
class ParallelReservationTest {

    private final String runA = "d5-A-" + UUID.randomUUID();
    private final String runB = "d5-B-" + UUID.randomUUID();

    @AfterEach
    void release() {
        Tdaas.release(runA);
        Tdaas.release(runB);
    }

    @Test
    void d5_parallel_runs_never_get_the_same_customer() throws Exception {
        int threadsPerRun = 10, perRequest = 3;
        ExecutorService pool = Executors.newFixedThreadPool(threadsPerRun * 2);
        CountDownLatch go = new CountDownLatch(1);   // release all threads at once
        List<Future<Response>> futures = new ArrayList<>();
        for (int i = 0; i < threadsPerRun * 2; i++) {
            String run = i % 2 == 0 ? runA : runB;
            futures.add(pool.submit(() -> { go.await(); return Tdaas.reserve(run, perRequest); }));
        }
        go.countDown();

        Map<String, Set<Integer>> byRun = Map.of(runA, new HashSet<>(), runB, new HashSet<>());
        List<Integer> all = new ArrayList<>();
        for (Future<Response> f : futures) {
            Response r = f.get(30, TimeUnit.SECONDS);
            assertThat(r.statusCode()).as(r.asString()).isEqualTo(201);
            List<Integer> ids = r.path("customerIds");
            all.addAll(ids);
            byRun.get(r.<String>path("runId")).addAll(ids);
        }
        pool.shutdown();

        assertThat(all).hasSize(threadsPerRun * 2 * perRequest).doesNotHaveDuplicates();
        assertThat(byRun.get(runA)).doesNotContainAnyElementsOf(byRun.get(runB));
    }
}

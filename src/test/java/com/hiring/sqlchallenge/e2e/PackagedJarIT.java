package com.hiring.sqlchallenge.e2e;

import com.hiring.sqlchallenge.e2e.StubHiringApi.Reply;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.hiring.sqlchallenge.e2e.StubHiringApi.REGISTER_PATH;
import static com.hiring.sqlchallenge.e2e.StubHiringApi.TOKEN;
import static com.hiring.sqlchallenge.e2e.StubHiringApi.WEBHOOK_PATH;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the repackaged jar exactly as the README says ({@code java -jar}, the
 * candidate in environment variables) against {@link StubHiringApi}, and checks
 * the process exit code. Runs in the {@code integration-test} phase, after
 * {@code package}, through the Maven Failsafe plugin.
 */
class PackagedJarIT {

    private StubHiringApi api;

    @BeforeEach
    void startApi() throws IOException {
        api = new StubHiringApi();
    }

    @AfterEach
    void stopApi() {
        api.close();
    }

    private record Run(int exitCode, String output) {
    }

    private Run runJar(Map<String, String> env) throws Exception {
        String jar = System.getProperty("app.jar");
        assertThat(jar).as("app.jar system property (set by the Failsafe plugin)").isNotBlank();
        assertThat(Path.of(jar)).exists();

        Path log = Files.createTempFile("challenge-run", ".log");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder pb = new ProcessBuilder(List.of(java, "-jar", jar,
                "--challenge.api.base-url=" + api.baseUrl(), "--challenge.retry.backoff-ms=20"))
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        pb.environment().keySet().removeIf(name -> name.startsWith("CANDIDATE_"));
        pb.environment().putAll(env);
        Process process = pb.start();
        try {
            assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("the job finishes on its own").isTrue();
            return new Run(process.exitValue(), Files.readString(log, StandardCharsets.UTF_8));
        } finally {
            process.destroyForcibly();
            Files.deleteIfExists(log);
        }
    }

    private static Map<String, String> candidate() {
        return Map.of("CANDIDATE_NAME", "Test User", "CANDIDATE_REG_NO", "REG12347",
                "CANDIDATE_EMAIL", "test@example.com");
    }

    @Test
    void submitsAndExitsZero() throws Exception {
        api.on(REGISTER_PATH, Reply.json(200, api.registration()))
                .on(WEBHOOK_PATH, Reply.json(503, "{}"), Reply.json(200, "{\"success\":true}"));

        Run run = runJar(candidate());

        assertThat(run.exitCode()).as(run.output()).isZero();
        assertThat(run.output()).contains("Selected question 1", "Challenge complete");
        assertThat(api.requestsTo(WEBHOOK_PATH)).hasSize(2)
                .allSatisfy(r -> assertThat(r.header("Authorization")).isEqualTo(TOKEN));
        assertThat(api.requestsTo(REGISTER_PATH).get(0).body()).contains("\"regNo\":\"REG12347\"");
    }

    @Test
    void rejectedSubmissionExitsNonZero() throws Exception {
        api.on(REGISTER_PATH, Reply.json(200, api.registration()))
                .on(WEBHOOK_PATH, Reply.json(401, "{}"));

        Run run = runJar(candidate());

        assertThat(run.exitCode()).as(run.output()).isNotZero();
        assertThat(run.output()).contains("Submitting the solution failed: HTTP 401");
        assertThat(api.requestsTo(WEBHOOK_PATH)).hasSize(1);
    }

    @Test
    void missingCandidateExitsNonZeroWithoutCalling() throws Exception {
        Run run = runJar(Map.of("CANDIDATE_NAME", "Test User", "CANDIDATE_REG_NO", "REG12347"));

        assertThat(run.exitCode()).isNotZero();
        assertThat(run.output()).contains("challenge.candidate.email");
        assertThat(api.requests()).isEmpty();
    }
}

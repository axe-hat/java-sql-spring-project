package com.hiring.sqlchallenge.e2e;

import com.hiring.sqlchallenge.SqlChallengeApplication;
import com.hiring.sqlchallenge.e2e.StubHiringApi.Recorded;
import com.hiring.sqlchallenge.e2e.StubHiringApi.Reply;
import com.hiring.sqlchallenge.exception.ChallengeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.hiring.sqlchallenge.e2e.StubHiringApi.REGISTER_PATH;
import static com.hiring.sqlchallenge.e2e.StubHiringApi.TOKEN;
import static com.hiring.sqlchallenge.e2e.StubHiringApi.WEBHOOK_PATH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The whole application, started the way {@code java -jar} starts it (autorun
 * on, no test profile), against {@link StubHiringApi} over real HTTP: binding
 * and validation, registration, query selection, the submit with its token,
 * retries, timeouts and the failure path.
 */
class ChallengeFlowE2ETest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private StubHiringApi api;

    @BeforeEach
    void startApi() throws IOException {
        api = new StubHiringApi();
    }

    @AfterEach
    void stopApi() {
        api.close();
    }

    /** Starts the app with command-line arguments; {@code overrides} replace the defaults below. */
    private ConfigurableApplicationContext run(String regNo, String... overrides) {
        Map<String, String> args = new LinkedHashMap<>();
        args.put("challenge.candidate.name", "Test User");
        args.put("challenge.candidate.reg-no", regNo);
        args.put("challenge.candidate.email", "test@example.com");
        args.put("challenge.api.base-url", api.baseUrl());
        args.put("challenge.retry.backoff-ms", "20");
        args.put("challenge.http.connect-timeout", "2s");
        args.put("challenge.http.read-timeout", "2s");
        for (String override : overrides) {
            String[] kv = override.replaceFirst("^--", "").split("=", 2);
            args.put(kv[0], kv[1]);
        }
        return new SpringApplicationBuilder(SqlChallengeApplication.class).run(args.entrySet().stream()
                .map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new));
    }

    private static String query(String resource) throws IOException {
        return new ClassPathResource(resource).getContentAsString(StandardCharsets.UTF_8).strip();
    }

    private static JsonNode json(Recorded request) {
        return JSON.readTree(request.body());
    }

    @Test
    void oddRegistrationNumberSubmitsQuestionOne() throws IOException {
        api.on(REGISTER_PATH, Reply.json(200, api.registration()))
                .on(WEBHOOK_PATH, Reply.json(200, "{\"success\":true,\"message\":\"Webhook processed\"}"));

        try (ConfigurableApplicationContext ctx = run("REG12347")) {
            assertThat(SpringApplication.exit(ctx)).isZero();
        }

        assertThat(api.requests()).extracting(Recorded::path).containsExactly(REGISTER_PATH, WEBHOOK_PATH);

        Recorded register = api.requestsTo(REGISTER_PATH).get(0);
        assertThat(register.method()).isEqualTo("POST");
        assertThat(register.header("Content-Type")).startsWith("application/json");
        JsonNode candidate = json(register);
        assertThat(candidate.get("name").asString()).isEqualTo("Test User");
        assertThat(candidate.get("regNo").asString()).isEqualTo("REG12347");
        assertThat(candidate.get("email").asString()).isEqualTo("test@example.com");
        assertThat(candidate.properties()).hasSize(3);

        Recorded submit = api.requestsTo(WEBHOOK_PATH).get(0);
        assertThat(submit.method()).isEqualTo("POST");
        assertThat(submit.header("Authorization")).isEqualTo(TOKEN);
        assertThat(json(submit).get("finalQuery").asString()).isEqualTo(query("queries/odd-question.sql"));
    }

    @Test
    void evenRegistrationNumberSubmitsQuestionTwo() throws IOException {
        api.on(REGISTER_PATH, Reply.json(200, api.registration()))
                .on(WEBHOOK_PATH, Reply.json(200, "{\"success\":true}"));

        try (ConfigurableApplicationContext ctx = run("REG12350")) {
            assertThat(SpringApplication.exit(ctx)).isZero();
        }

        Recorded submit = api.requestsTo(WEBHOOK_PATH).get(0);
        assertThat(json(submit).get("finalQuery").asString()).isEqualTo(query("queries/even-question.sql"));
    }

    @Test
    void transientFailuresOnBothCallsAreRetried() {
        api.on(REGISTER_PATH, Reply.json(503, "{}"), Reply.json(200, api.registration()))
                .on(WEBHOOK_PATH, Reply.json(502, "{}"), Reply.json(500, "{}"), Reply.json(200, "{\"success\":true}"));

        try (ConfigurableApplicationContext ctx = run("REG12347")) {
            assertThat(SpringApplication.exit(ctx)).isZero();
        }

        assertThat(api.requestsTo(REGISTER_PATH)).hasSize(2);
        assertThat(api.requestsTo(WEBHOOK_PATH)).hasSize(3)
                .allSatisfy(r -> assertThat(r.header("Authorization")).isEqualTo(TOKEN));
    }

    @Test
    void rejectedTokenFailsTheRunWithoutRetrying() {
        api.on(REGISTER_PATH, Reply.json(200, api.registration()))
                .on(WEBHOOK_PATH, Reply.json(401, "{\"error\":\"invalid token\"}"));

        // the runner's exception leaves SpringApplication.run, so java -jar exits non-zero
        assertThatThrownBy(() -> run("REG12347").close())
                .isInstanceOf(ChallengeException.class)
                .hasMessage("Submitting the solution failed: HTTP 401 Unauthorized")
                .hasCauseInstanceOf(HttpClientErrorException.class);

        assertThat(api.requestsTo(WEBHOOK_PATH)).hasSize(1);
    }

    @Test
    void anEndpointThatNeverAnswersTimesOutAndGivesUp() {
        api.on(REGISTER_PATH, Reply.json(200, api.registration()))
                .on(WEBHOOK_PATH, Reply.slow(5_000));

        long started = System.nanoTime();
        assertThatThrownBy(() -> run("REG12347", "--challenge.http.read-timeout=300ms",
                "--challenge.retry.max-attempts=2").close())
                .isInstanceOf(ChallengeException.class)
                .hasMessageStartingWith("Submitting the solution failed");
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(api.requestsTo(WEBHOOK_PATH)).hasSize(2);
        assertThat(elapsedMs).isLessThan(4_000);   // two 300 ms timeouts, not the 5 s the server would take
    }

    @Test
    void missingCandidateDetailsStopTheAppBeforeAnyCall() {
        assertThatThrownBy(() -> run("REG12347", "--challenge.candidate.email=").close())
                .hasStackTraceContaining("challenge.candidate.email");

        assertThat(api.requests()).isEmpty();
    }

    @Test
    void autorunOffMakesNoCalls() {
        try (ConfigurableApplicationContext ctx = run("REG12347", "--challenge.autorun=false")) {
            assertThat(ctx.isActive()).isTrue();
        }
        assertThat(api.requests()).isEmpty();
    }
}

package com.hiring.sqlchallenge.client;

import com.hiring.sqlchallenge.config.ChallengeProperties;
import com.hiring.sqlchallenge.exception.ChallengeException;
import com.hiring.sqlchallenge.model.SolutionRequest;
import com.hiring.sqlchallenge.model.WebhookRequest;
import com.hiring.sqlchallenge.model.WebhookResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Request and response mapping (Jackson 3) against a {@link MockRestServiceServer}. */
class HiringApiClientTest {

    private MockRestServiceServer server;
    private HiringApiClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();

        ChallengeProperties props = new ChallengeProperties();
        props.getApi().setBaseUrl("http://api.test");
        props.getApi().setGeneratePath("/generateWebhook/JAVA");

        client = new HiringApiClient(builder, props);
    }

    @Test
    void generateWebhookMapsResponse() {
        server.expect(requestTo("http://api.test/generateWebhook/JAVA"))
                .andExpect(method(POST))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.name").value("Test User"))
                .andExpect(jsonPath("$.regNo").value("TST0011"))
                .andExpect(jsonPath("$.email").value("test@example.com"))
                .andRespond(withSuccess(
                        "{\"webhook\":\"http://hook/submit\",\"accessToken\":\"tok\"}",
                        MediaType.APPLICATION_JSON));

        WebhookResponse response = client.generateWebhook(
                new WebhookRequest("Test User", "TST0011", "test@example.com"));

        assertThat(response.webhook()).isEqualTo("http://hook/submit");
        assertThat(response.accessToken()).isEqualTo("tok");
        server.verify();
    }

    @Test
    void unknownResponseFieldsAreIgnored() {
        server.expect(requestTo("http://api.test/generateWebhook/JAVA"))
                .andRespond(withSuccess(
                        "{\"webhook\":\"http://hook/submit\",\"accessToken\":\"tok\",\"expiresIn\":3600}",
                        MediaType.APPLICATION_JSON));

        WebhookResponse response = client.generateWebhook(
                new WebhookRequest("Test User", "TST0011", "test@example.com"));

        assertThat(response).isEqualTo(new WebhookResponse("http://hook/submit", "tok"));
        server.verify();
    }

    @Test
    void submitSolutionSendsTokenAndQuery() {
        server.expect(requestTo("http://hook/submit"))
                .andExpect(method(POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "tok"))
                .andExpect(jsonPath("$.finalQuery").value("SELECT 1"))
                .andRespond(withSuccess("{\"success\":true}", MediaType.APPLICATION_JSON));

        String result = client.submitSolution(
                "http://hook/submit", "tok", new SolutionRequest("SELECT 1"));

        assertThat(result).contains("success");
        server.verify();
    }

    @Test
    void unusableWebhookUrlIsReportedWithoutACall() {
        for (String bad : new String[] {"not a url", "/relative/path", "ftp://hook/submit", null}) {
            assertThatThrownBy(() -> client.submitSolution(bad, "tok", new SolutionRequest("SELECT 1")))
                    .isInstanceOf(ChallengeException.class)
                    .hasMessageContaining("unusable webhook URL");
        }
        server.verify();
    }
}

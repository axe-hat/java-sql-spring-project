package com.hiring.sqlchallenge.client;

import com.hiring.sqlchallenge.config.ChallengeProperties;
import com.hiring.sqlchallenge.exception.ChallengeException;
import com.hiring.sqlchallenge.model.SolutionRequest;
import com.hiring.sqlchallenge.model.WebhookRequest;
import com.hiring.sqlchallenge.model.WebhookResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.retry.RetryListener;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryState;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.core.retry.Retryable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.net.URI;
import java.time.Duration;
import java.util.function.Supplier;

/**
 * Thin, typed wrapper over the two HTTP calls the challenge needs.
 *
 * <p>Both calls retry with exponential backoff (Spring Framework's core
 * {@link RetryTemplate}), but only on failures that can succeed on a second
 * attempt: a 5xx response or a network / timeout error. A 4xx response (bad
 * request, rejected token) is not retried; it fails the run straight away with
 * the status in the message.
 */
@Component
public class HiringApiClient {

    private static final Logger log = LoggerFactory.getLogger(HiringApiClient.class);

    private final RestClient restClient;
    private final ChallengeProperties props;
    private final RetryTemplate retryTemplate;

    public HiringApiClient(RestClient.Builder builder, ChallengeProperties props) {
        this.props = props;
        this.restClient = builder.baseUrl(props.getApi().getBaseUrl()).build();
        this.retryTemplate = retryTemplate(props.getRetry());
    }

    /** Register and receive the submit URL plus access token. */
    public WebhookResponse generateWebhook(WebhookRequest request) {
        WebhookResponse response = call("Registration", () -> {
            log.info("Registering with the hiring API");
            return restClient.post()
                    .uri(props.getApi().getGeneratePath())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(WebhookResponse.class);
        });
        if (response == null || isBlank(response.webhook()) || isBlank(response.accessToken())) {
            throw new ChallengeException("Registration returned an incomplete response");
        }
        return response;
    }

    /** Submit the final query to the webhook returned by registration. */
    public String submitSolution(String webhookUrl, String accessToken, SolutionRequest solution) {
        URI target = toUri(webhookUrl);
        return call("Submitting the solution", () -> {
            log.info("Submitting solution to {}", target);
            return restClient.post()
                    .uri(target)
                    .header(HttpHeaders.AUTHORIZATION, accessToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(solution)
                    .retrieve()
                    .body(String.class);
        });
    }

    /**
     * Runs the call under the retry policy. Whatever finally fails it (a 4xx at
     * once, or the last transient error once the attempts run out) becomes a
     * {@link ChallengeException} that names the HTTP status.
     */
    private <T> T call(String what, Supplier<T> request) {
        try {
            return retryTemplate.invoke(request);
        } catch (RestClientException ex) {
            throw new ChallengeException(what + " failed: " + describe(ex), ex);
        }
    }

    static RetryTemplate retryTemplate(ChallengeProperties.Retry retry) {
        RetryPolicy policy = RetryPolicy.builder()
                .includes(HttpServerErrorException.class, ResourceAccessException.class)
                .maxRetries(retry.getMaxAttempts() - 1L)
                .delay(Duration.ofMillis(retry.getBackoffMs()))
                .multiplier(retry.getMultiplier())
                .maxDelay(Duration.ofMillis(Math.max(retry.getMaxBackoffMs(), retry.getBackoffMs())))
                .build();
        RetryTemplate template = new RetryTemplate(policy);
        template.setRetryListener(new RetryListener() {
            @Override
            public void onRetryFailure(RetryPolicy retryPolicy, Retryable<?> retryable, RetryState state,
                                       Throwable failure) {
                log.warn("Retry {} of {} failed: {}", state.getRetryCount(), retry.getMaxAttempts() - 1,
                        failure.getMessage());
            }
        });
        return template;
    }

    /** The webhook URL comes from the API, so a malformed one is reported, not thrown raw. */
    private static URI toUri(String webhookUrl) {
        try {
            URI uri = URI.create(webhookUrl);
            if (!uri.isAbsolute() || !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))) {
                throw new IllegalArgumentException("not an absolute http(s) URL");
            }
            return uri;
        } catch (IllegalArgumentException | NullPointerException ex) {
            throw new ChallengeException("Registration returned an unusable webhook URL: " + webhookUrl, ex);
        }
    }

    private static String describe(RestClientException ex) {
        if (ex instanceof RestClientResponseException rex) {
            return "HTTP " + rex.getStatusCode().value() + " " + rex.getStatusText();
        }
        return ex.getMessage();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}

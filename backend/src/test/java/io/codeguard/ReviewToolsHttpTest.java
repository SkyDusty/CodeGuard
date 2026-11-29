package io.codeguard;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "CODEGUARD_REPO_PATH=")
class ReviewToolsHttpTest {
    private static final String TOKEN = UUID.randomUUID().toString();
    private static final String VALID_BODY = """
            {"callId":"test-call","args":{}}
            """;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void tokenProperty(DynamicPropertyRegistry registry) {
        registry.add("codeguard.local-token", () -> TOKEN);
    }

    @Test
    void generatesFreshSyntheticValueForEachAuthorizedCall() throws Exception {
        var first = post("m1-demo", "getChangeSummary", TOKEN, VALID_BODY);
        var second = post("m1-demo", "getChangeSummary", TOKEN, VALID_BODY);

        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(second.statusCode()).isEqualTo(200);
        String firstCode = JSON.readTree(first.body()).path("probeCode").asText();
        assertThat(firstCode).matches("cg-[0-9a-f-]{36}");
        assertThat(JSON.readTree(second.body()).path("probeCode").asText()).isNotEqualTo(firstCode);
    }

    @Test
    void rejectsInvalidTokenBeforeReturningToolData() throws Exception {
        var response = post("m1-demo", "getChangeSummary", UUID.randomUUID().toString(), VALID_BODY);
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).contains("INVALID_TOKEN").doesNotContain("probeCode");
    }

    @Test
    void rejectsUnregisteredToolAndReview() throws Exception {
        var unknownTool = post("m1-demo", "unregisteredTool", TOKEN, VALID_BODY);
        assertThat(unknownTool.statusCode()).isEqualTo(404);
        assertThat(unknownTool.body()).contains("UNKNOWN_TOOL");
        var unknownReview = post("other-review", "getChangeSummary", TOKEN, VALID_BODY);
        assertThat(unknownReview.statusCode()).isEqualTo(404);
        assertThat(unknownReview.body()).contains("UNKNOWN_REVIEW");
    }

    @Test
    void rejectsUnexpectedArguments() throws Exception {
        var response = post("m1-demo", "getChangeSummary", TOKEN,
                """
                {"callId":"test-call","args":{"path":"outside"}}
                """);
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("INVALID_ARGUMENTS");
    }

    private HttpResponse<String> post(String reviewId, String tool, String token, String body)
            throws Exception {
        var request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/internal/reviews/" + reviewId + "/tools/" + tool))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}

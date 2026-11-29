package io.codeguard;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class M5JobsHttpTest {
    @TempDir Path temp;
    final ObjectMapper json = new ObjectMapper();
    final String token = UUID.randomUUID().toString();
    ReviewWorkflow workflow;
    AgentProcess agent;
    MockMvc http;
    M2Fixture fixture;

    @BeforeEach
    void prepare() throws Exception {
        fixture = M2Fixture.create(temp.resolve("repo"));
        var env = new MockEnvironment().withProperty("CODEGUARD_EVIDENCE_DIR", temp.resolve("data").toString())
                .withProperty("CODEGUARD_LOCAL_TOKEN", token).withProperty("CODEGUARD_REVIEW_QUEUE_CAPACITY", "1");
        var m2 = new M2ReviewTools(env, json);
        var m4 = new M4ReviewTools(env, m2, json);
        agent = mock(AgentProcess.class);
        workflow = new ReviewWorkflow(env, m2.evidence, json, () -> 8080, agent, mock(VerificationRunner.class));
        http = MockMvcBuilders.standaloneSetup(new ReviewJobController(token, workflow),
                new ReviewToolsController(token, m2, m4, workflow)).build();
    }

    @AfterEach void close() { if (workflow != null) { workflow.close(); } }

    @Test
    void returns202WithoutWaitingAndKeepsQueriesResponsive() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(agent.run(any(), any(), anyString(), anyInt(), anyString(), anyInt(), anyInt())).thenAnswer(call -> {
            entered.countDown(); release.await(); return new AgentProcess.Outcome(false, "UNIT_EXIT", 0);
        });
        try {
            http.perform(post("/reviews").contentType(MediaType.APPLICATION_JSON).content(body("first", fixture.defect())))
                    .andExpect(status().isUnauthorized());
            long start = System.nanoTime();
            String id = submit("first", fixture.defect(), 202);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(1_500);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            http.perform(get("/reviews/" + id).header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("ANALYZING"));
            http.perform(get("/reviews/" + id + "/report").header("Authorization", "Bearer " + token))
                    .andExpect(status().isConflict());
            http.perform(get("/reviews/" + id)).andExpect(status().isUnauthorized());
            assertThat(submit("first", fixture.defect(), 202)).isEqualTo(id);
            submit("first", fixture.normal(), 409);
            submit("second", fixture.normal(), 202);
            submit("full", fixture.normal(), 429);
        } finally { release.countDown(); }
    }

    @Test
    void readsOnlyCompletedReportAndItsActualTaskEvidence() throws Exception {
        when(agent.run(any(), any(), anyString(), anyInt(), anyString(), anyInt(), anyInt())).thenAnswer(call -> {
            ReviewSession session = call.getArgument(0);
            session.initialSummary();
            session.execute("inspect", "inspectCode", Map.of("side", "TARGET", "path", M2Fixture.POLICY, "startLine", 4));
            session.execute("submit", "submitReview", Map.of("summary", "unit-only", "findings", List.of(), "coverageNote", "unit-only"));
            session.publish();
            return new AgentProcess.Outcome(true, "", 0);
        });
        String id = submit("complete", fixture.defect(), 202);
        ReviewWorkflowTest.awaitTerminal(workflow, id);
        http.perform(get("/reviews/" + id + "/report").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.targetCommit").value(fixture.defect()))
                .andExpect(jsonPath("$.codeCoverage[0].fileLineCount").value(6))
                .andExpect(jsonPath("$.codeCoverage[0].completeFile").value(false))
                .andExpect(jsonPath("$.agentAnalysis.summary").value("unit-only"))
                .andExpect(jsonPath("$.agentAnalysis.coverageClaimsVerified").value(false));
        String evidenceId = workflow.report(id).path("evidence").get(0).path("evidenceId").asText();
        http.perform(get("/reviews/" + id + "/evidence/" + evidenceId).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        String other = submit("other", fixture.normal(), 202);
        ReviewWorkflowTest.awaitTerminal(workflow, other);
        http.perform(get("/reviews/" + other + "/evidence/" + evidenceId).header("Authorization", "Bearer " + token))
                .andExpect(status().isNotFound());
        http.perform(post("/internal/reviews/" + id + "/tools/inspectCode").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"callId\":\"late\",\"args\":{}}"))
                .andExpect(status().isConflict());
        assertThat(workflow.status(id).state()).isEqualTo(ReviewJob.State.COMPLETED);
    }

    @Test
    void rejectsMalformedInputAndUnknownJobs() throws Exception {
        http.perform(post("/reviews").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        http.perform(get("/reviews/not-a-uuid").header("Authorization", "Bearer " + token)).andExpect(status().isBadRequest());
        http.perform(get("/reviews/" + UUID.randomUUID()).header("Authorization", "Bearer " + token)).andExpect(status().isNotFound());
    }

    private String submit(String request, String target, int expectedStatus) throws Exception {
        String response = http.perform(post("/reviews").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body(request, target)))
                .andExpect(status().is(expectedStatus)).andReturn().getResponse().getContentAsString();
        return json.readTree(response).path("reviewId").asText();
    }

    private String body(String request, String target) throws Exception {
        return json.writeValueAsString(Map.of("repoPath", fixture.repo().toString(), "baseSha", fixture.base(),
                "targetSha", target, "requestId", request));
    }
}

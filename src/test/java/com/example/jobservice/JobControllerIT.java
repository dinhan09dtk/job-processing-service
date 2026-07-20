package com.example.jobservice;

import com.example.jobservice.support.AbstractPostgresIT;
import com.example.jobservice.web.dto.CreateJobRequest;
import com.example.jobservice.web.dto.JobResponse;
import com.example.jobservice.web.dto.PageResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.boot.test.web.client.TestRestTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class JobControllerIT extends AbstractPostgresIT {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void createJob_returnsCreatedJobWithPendingStatus() {
        CreateJobRequest request = new CreateJobRequest("EMAIL", payload("recipient", "test@example.com"));

        ResponseEntity<JobResponse> response = restTemplate.postForEntity("/api/jobs", request, JobResponse.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JobResponse body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.id()).isNotNull();
        assertThat(body.type()).isEqualTo("EMAIL");
        assertThat(body.status()).isEqualTo("PENDING");
        assertThat(body.retryCount()).isZero();
    }

    @Test
    void getJob_returnsJobDetails() {
        JobResponse created = createJob("EMAIL", payload("recipient", "a@b.com"));

        ResponseEntity<JobResponse> response = restTemplate.getForEntity("/api/jobs/" + created.id(), JobResponse.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().id()).isEqualTo(created.id());
    }

    @Test
    void getJob_returns404WhenJobDoesNotExist() {
        ResponseEntity<ProblemDetail> response =
                restTemplate.getForEntity("/api/jobs/" + UUID.randomUUID(), ProblemDetail.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void listJobs_filtersByStatusAndPaginates() {
        for (int i = 0; i < 3; i++) {
            createJob("REPORT", payload("index", String.valueOf(i)));
        }

        ResponseEntity<PageResponse<JobResponse>> response = restTemplate.exchange(
                "/api/jobs?status=PENDING&page=0&size=2", HttpMethod.GET, null,
                new ParameterizedTypeReference<>() {});

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        PageResponse<JobResponse> page = response.getBody();
        assertThat(page).isNotNull();
        assertThat(page.content()).hasSize(2);
        assertThat(page.size()).isEqualTo(2);
        // Exactly 3: AbstractPostgresIT truncates before each test, so a looser bound here would
        // hide precisely the leakage that truncation exists to prevent.
        assertThat(page.totalElements()).isEqualTo(3);
        assertThat(page.totalPages()).isEqualTo(2);
        assertThat(page.content()).allSatisfy(job -> assertThat(job.status()).isEqualTo("PENDING"));
    }

    @Test
    void createJob_rejectsTypeWithNoRegisteredProcessor() {
        CreateJobRequest request = new CreateJobRequest("EMIAL", payload("recipient", "a@b.com"));

        ResponseEntity<ProblemDetail> response =
                restTemplate.postForEntity("/api/jobs", request, ProblemDetail.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getDetail())
                .contains("EMIAL")
                .contains("EMAIL", "REPORT", "SMS");
    }

    @ParameterizedTest(name = "accepts job type {0}")
    @ValueSource(strings = {"EMAIL", "SMS", "REPORT"})
    void createJob_acceptsEveryRegisteredType(String type) {
        ResponseEntity<JobResponse> response = restTemplate.postForEntity(
                "/api/jobs", new CreateJobRequest(type, payload("k", "v")), JobResponse.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().type()).isEqualTo(type);
    }

    @Test
    void correlationId_echoedWhenSafeValueProvided() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Correlation-Id", "review-check-123");

        ResponseEntity<String> response = restTemplate.exchange(
                "/api/jobs", HttpMethod.GET, new HttpEntity<>(headers), String.class);

        assertThat(response.getHeaders().getFirst("X-Correlation-Id")).isEqualTo("review-check-123");
    }

    @Test
    void correlationId_generatedWhenCallerSendsNone() {
        ResponseEntity<String> response = restTemplate.getForEntity("/api/jobs", String.class);

        assertThat(response.getHeaders().getFirst("X-Correlation-Id")).isNotBlank();
    }

    /**
     * Pins the wire format. Every other test here deserialises into {@link JobResponse}, so renaming
     * a field would rename both sides at once and stay green while breaking every real client. This
     * also fails if an internal column such as lockedBy or version ever leaks into the response.
     */
    @Test
    void jobResponse_exposesExactlyItsPublicFields() throws Exception {
        JobResponse created = createJob("EMAIL", payload("recipient", "a@b.com"));

        ResponseEntity<String> raw = restTemplate.getForEntity("/api/jobs/" + created.id(), String.class);

        JsonNode json = objectMapper.readTree(raw.getBody());
        assertThat(json.fieldNames()).toIterable().containsExactlyInAnyOrder(
                "id", "type", "payload", "status", "createdAt", "updatedAt", "retryCount", "errorMessage");
    }

    private JobResponse createJob(String type, ObjectNode payload) {
        CreateJobRequest request = new CreateJobRequest(type, payload);
        ResponseEntity<JobResponse> response = restTemplate.postForEntity("/api/jobs", request, JobResponse.class);
        return response.getBody();
    }

    private ObjectNode payload(String key, String value) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put(key, value);
        return node;
    }
}

package org.openphc.tiberbu.cce.emitter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.openphc.tiberbu.cce.emitter.exception.GlobalExceptionHandler;
import org.openphc.tiberbu.cce.emitter.service.CollectorForwardingService;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * What happens when the Collector call gives up, seen from outside: the HTTP answer, the number of
 * Collector calls, the metrics and the log lines.
 *
 * <p>Each test sends one real request to {@code POST /inbound}. A WireMock Collector answers. The
 * tests check:
 * <ul>
 *   <li>a 5xx is tried 3 times, then the event fails with "failed after all retries";</li>
 *   <li>a 5xx followed by a 2xx is tried twice and succeeds;</li>
 *   <li>a 4xx is tried once and is never counted as "retries used up";</li>
 *   <li>an unreadable Collector answer is tried once and answers 500;</li>
 *   <li>a failed entry next to a good one keeps the "failed after all retries" reason.</li>
 * </ul>
 * These outcomes must not change when the retry library changes.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class CollectorGiveUpIntegrationTest {

    private static final String PATIENT_ID = "KE-SHRP-GIVEUP-0001";
    private static final String FACILITY = "FAC-0001";
    private static final String RETRIES_EXHAUSTED_METRIC = "tiberbu.cce.emitter.collector.retries";
    private static final String REJECTED_METRIC = "tiberbu.cce.emitter.entries.rejected";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final WireMockServer collectorMock =
            new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());

    @Autowired
    private RestTestClient restClient;

    @Autowired
    private MeterRegistry meterRegistry;

    private final ListAppender<ILoggingEvent> forwardingLogs = new ListAppender<>();
    private final ListAppender<ILoggingEvent> errorHandlerLogs = new ListAppender<>();

    @DynamicPropertySource
    static void collectorProperties(DynamicPropertyRegistry registry) {
        collectorMock.start();
        registry.add("cce.collector.url", () -> "http://localhost:" + collectorMock.port());
        registry.add("cce.collector.events-path", () -> "/v1/events");
        registry.add("cce.collector.auth.token", () -> "give-up-test-token");
        registry.add("cce.collector.retry.max-attempts", () -> 3);
        registry.add("cce.collector.retry.backoff-ms", () -> 10);
        registry.add("cce.emitter.facility-filter.ids", () -> FACILITY);
    }

    @BeforeAll
    static void stubCollector() {
        stubStatus("GIVEUP-500", 500, "Internal Server Error");
        stubStatus("REJECT-422", 422, """
                {"error": {"code": "VALIDATION_ERROR", "message": "type is required"}}""");
        collectorMock.stubFor(post(urlEqualTo("/v1/events"))
                .withRequestBody(matchingJsonPath("$.data.id", equalTo("GARBLED-202")))
                .willReturn(aResponse().withStatus(202).withHeader("Content-Type", "application/json")
                        .withBody("this is not json")));
        collectorMock.stubFor(post(urlEqualTo("/v1/events"))
                .withRequestBody(matchingJsonPath("$.data.id", equalTo("MIXED-OK")))
                .willReturn(acceptedAnswer()));
        collectorMock.stubFor(post(urlEqualTo("/v1/events"))
                .withRequestBody(matchingJsonPath("$.data.id", equalTo("FLAKY-503")))
                .inScenario("flaky").whenScenarioStateIs("Started")
                .willReturn(aResponse().withStatus(503).withBody("Service Unavailable"))
                .willSetStateTo("recovered"));
        collectorMock.stubFor(post(urlEqualTo("/v1/events"))
                .withRequestBody(matchingJsonPath("$.data.id", equalTo("FLAKY-503")))
                .inScenario("flaky").whenScenarioStateIs("recovered")
                .willReturn(acceptedAnswer()));
    }

    @AfterAll
    static void stopCollector() {
        collectorMock.stop();
    }

    @BeforeEach
    void captureLogs() {
        collectorMock.resetRequests();
        attach(CollectorForwardingService.class, forwardingLogs);
        attach(GlobalExceptionHandler.class, errorHandlerLogs);
    }

    @AfterEach
    void releaseLogs() {
        ((Logger) LoggerFactory.getLogger(CollectorForwardingService.class)).detachAppender(forwardingLogs);
        ((Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class)).detachAppender(errorHandlerLogs);
    }

    @Test
    @DisplayName("5xx every time: 3 calls, 502 'failed after all retries', retries metric +1, one ERROR log with the MDC")
    void serverErrorEveryTimeGivesUpAfterThreeCalls() {
        double retriesBefore = count(RETRIES_EXHAUSTED_METRIC);
        double rejectedBefore = count(REJECTED_METRIC);

        ResponseEntity<String> response = postInbound(bundleOf(consentEntry("GIVEUP-500")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        JsonNode error = JSON.readTree(response.getBody()).path("error");
        assertThat(error.path("code").asString()).isEqualTo("COLLECTOR_FORWARDING_ERROR");
        assertThat(error.path("message").asString())
                .isEqualTo("Collector forwarding failed after all retries: Collector returned 500");
        collectorMock.verify(3, postRequestedFor(urlEqualTo("/v1/events")));
        assertThat(count(RETRIES_EXHAUSTED_METRIC) - retriesBefore).isEqualTo(1.0);
        assertThat(count(REJECTED_METRIC) - rejectedBefore).isZero();

        assertThat(messages(forwardingLogs, Level.WARN))
                .filteredOn(message -> message.contains("Collector server error"))
                .hasSize(3)
                .allMatch(message -> message.endsWith("HTTP 500 (will retry)"));
        List<ILoggingEvent> gaveUp = events(forwardingLogs, Level.ERROR);
        assertThat(gaveUp).hasSize(1);
        assertThat(gaveUp.get(0).getFormattedMessage())
                .startsWith("All retry attempts exhausted for CloudEvent id=")
                .endsWith(" — Collector returned 500");
        assertThat(gaveUp.get(0).getMDCPropertyMap()).containsEntry("subject", PATIENT_ID);
    }

    @Test
    @DisplayName("503 then 202: 2 calls, 202 forwarded, retries metric unchanged, no ERROR log")
    void serverErrorThenSuccessStopsRetrying() {
        double retriesBefore = count(RETRIES_EXHAUSTED_METRIC);

        ResponseEntity<String> response = postInbound(bundleOf(consentEntry("FLAKY-503")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        JsonNode event = JSON.readTree(response.getBody()).path("events").get(0);
        assertThat(event.path("outcome").asString()).isEqualTo("forwarded");
        assertThat(event.path("collectorStatus").asString()).isEqualTo("accepted");
        collectorMock.verify(2, postRequestedFor(urlEqualTo("/v1/events")));
        assertThat(count(RETRIES_EXHAUSTED_METRIC) - retriesBefore).isZero();
        assertThat(events(forwardingLogs, Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("4xx: 1 call, 422 COLLECTOR_CLIENT_ERROR, rejected metric +1, retries metric unchanged, two WARN logs")
    void clientErrorIsNeverRetried() {
        double retriesBefore = count(RETRIES_EXHAUSTED_METRIC);
        double rejectedBefore = count(REJECTED_METRIC);

        ResponseEntity<String> response = postInbound(bundleOf(consentEntry("REJECT-422")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        JsonNode error = JSON.readTree(response.getBody()).path("error");
        assertThat(error.path("code").asString()).isEqualTo("COLLECTOR_CLIENT_ERROR");
        assertThat(error.path("message").asString()).isEqualTo("""
                Collector returned 422: {"error": {"code": "VALIDATION_ERROR", "message": "type is required"}}""");
        collectorMock.verify(1, postRequestedFor(urlEqualTo("/v1/events")));
        assertThat(count(REJECTED_METRIC) - rejectedBefore).isEqualTo(1.0);
        assertThat(count(RETRIES_EXHAUSTED_METRIC) - retriesBefore).isZero();

        assertThat(messages(forwardingLogs, Level.WARN)).satisfiesExactly(
                rejected -> assertThat(rejected).startsWith("Collector rejected CloudEvent id=").contains("HTTP 422"),
                notRetried -> assertThat(notRetried).startsWith("Non-retryable client error for CloudEvent id=")
                        .endsWith(" — " + error.path("message").asString()));
        assertThat(events(forwardingLogs, Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("unreadable 2xx answer: 1 call, 500 INTERNAL_ERROR, retries metric unchanged")
    void unexpectedFailureIsNotRetried() {
        double retriesBefore = count(RETRIES_EXHAUSTED_METRIC);

        ResponseEntity<String> response = postInbound(bundleOf(consentEntry("GARBLED-202")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        JsonNode error = JSON.readTree(response.getBody()).path("error");
        assertThat(error.path("code").asString()).isEqualTo("INTERNAL_ERROR");
        assertThat(error.path("message").asString()).isEqualTo("An unexpected error occurred");
        collectorMock.verify(1, postRequestedFor(urlEqualTo("/v1/events")));
        assertThat(count(RETRIES_EXHAUSTED_METRIC) - retriesBefore).isZero();

        assertThat(messages(forwardingLogs, Level.ERROR)).singleElement(InstanceOfAssertFactories.STRING)
                .startsWith("Unexpected error forwarding CloudEvent id=");
        ILoggingEvent handled = events(errorHandlerLogs, Level.ERROR).get(0);
        assertThat(handled.getFormattedMessage()).isEqualTo("Unexpected error");
        assertThat(throwableMessages(handled.getThrowableProxy()))
                .anyMatch(message -> message.startsWith("Unexpected error forwarding to Collector: "));
    }

    @Test
    @DisplayName("a failed entry next to a forwarded one: 202, the failed entry's reason says 'failed after all retries'")
    void failedSiblingKeepsTheGiveUpReason() {
        double retriesBefore = count(RETRIES_EXHAUSTED_METRIC);

        ResponseEntity<String> response = postInbound(bundleOf(consentEntry("GIVEUP-500"), consentEntry("MIXED-OK")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        JsonNode events = JSON.readTree(response.getBody()).path("events");
        assertThat(events).hasSize(2);
        JsonNode failed = events.get(0).path("outcome").asString().equals("failed") ? events.get(0) : events.get(1);
        assertThat(failed.path("outcome").asString()).isEqualTo("failed");
        assertThat(failed.path("reason").asString())
                .isEqualTo("Collector forwarding failed after all retries: Collector returned 500");
        collectorMock.verify(4, postRequestedFor(urlEqualTo("/v1/events")));
        assertThat(count(RETRIES_EXHAUSTED_METRIC) - retriesBefore).isEqualTo(1.0);
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private static void stubStatus(String resourceId, int status, String body) {
        collectorMock.stubFor(post(urlEqualTo("/v1/events"))
                .withRequestBody(matchingJsonPath("$.data.id", equalTo(resourceId)))
                .willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/json")
                        .withBody(body)));
    }

    private static ResponseDefinitionBuilder acceptedAnswer() {
        return aResponse().withStatus(202).withHeader("Content-Type", "application/json").withBody("""
                {"data": {"eventId": "evt-1", "status": "accepted", "correlationId": "corr-1", "timestamp": "2026-09-01T11:55:43Z"}}""");
    }

    private static String consentEntry(String resourceId) {
        return """
                {"request": {"method": "PUT", "url": "Consent/%s"},
                 "resource": {"resourceType": "Consent", "id": "%s", "status": "active",
                   "patient": {"reference": "Patient/%s"},
                   "organization": [{"reference": "Organization/%s"}]}}"""
                .formatted(resourceId, resourceId, PATIENT_ID, FACILITY);
    }

    private static String bundleOf(String... entries) {
        return """
                {"meta": {"bundleId": "give-up-test"},
                 "resource": {"resourceType": "Bundle", "type": "transaction", "entry": [%s]}}"""
                .formatted(String.join(",", entries));
    }

    private ResponseEntity<String> postInbound(String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return HttpCalls.post(restClient, "/inbound", body, headers);
    }

    private double count(String counterName) {
        Counter counter = meterRegistry.find(counterName).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private static void attach(Class<?> loggerOwner, ListAppender<ILoggingEvent> appender) {
        appender.list.clear();
        appender.start();
        ((Logger) LoggerFactory.getLogger(loggerOwner)).addAppender(appender);
    }

    private static List<ILoggingEvent> events(ListAppender<ILoggingEvent> appender, Level level) {
        return appender.list.stream().filter(event -> event.getLevel() == level).toList();
    }

    private static List<String> messages(ListAppender<ILoggingEvent> appender, Level level) {
        return events(appender, level).stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    private static List<String> throwableMessages(IThrowableProxy throwable) {
        List<String> messages = new ArrayList<>();
        for (IThrowableProxy current = throwable; current != null; current = current.getCause()) {
            messages.add(current.getMessage() == null ? "" : current.getMessage());
        }
        return messages;
    }
}

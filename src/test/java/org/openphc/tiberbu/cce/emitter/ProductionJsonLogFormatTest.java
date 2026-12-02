package org.openphc.tiberbu.cce.emitter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import org.junit.jupiter.api.Test;
import org.springframework.boot.logging.logback.StructuredLogEncoder;
import org.springframework.core.env.Environment;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code prod} profile's JSON log line, as written by the encoder in logback-spring.xml.
 *
 * <p>It must keep the Logstash field names the old LogstashEncoder wrote, so log searches and
 * dashboards keep working: {@code @timestamp}, {@code @version}, {@code message},
 * {@code logger_name}, {@code thread_name}, {@code level}, {@code level_value},
 * {@code stack_trace}, and every MDC key as its own top-level key.
 */
class ProductionJsonLogFormatTest {

    @Test
    void writesTheLogstashFieldsAndEveryMdcKey() {
        LoggerContext loggerContext = new LoggerContext();
        loggerContext.putObject(Environment.class.getName(), new MockEnvironment());
        StructuredLogEncoder encoder = new StructuredLogEncoder();
        encoder.setContext(loggerContext);
        encoder.setFormat("logstash");
        encoder.setCharset(StandardCharsets.UTF_8);
        encoder.start();

        Logger logger = loggerContext.getLogger("org.openphc.tiberbu.cce.emitter.service.CollectorForwardingService");
        LoggingEvent event = new LoggingEvent(Logger.class.getName(), logger, Level.ERROR,
                "All retry attempts exhausted for CloudEvent id={}", new IllegalStateException("Collector returned 503"),
                new Object[] {"evt-001"});
        event.setThreadName("http-nio-8080-exec-1");
        event.setMDCPropertyMap(Map.of(
                "correlationId", "corr-1",
                "source", "tiberbu",
                "eventType", "Consent",
                "subject", "KE-SHRP-0001"));

        String line = new String(encoder.encode(event), StandardCharsets.UTF_8);
        JsonNode json = JsonMapper.builder().build().readTree(line);

        assertThat(line).endsWith("\n").doesNotContain("\n{");
        assertThat(json.path("@timestamp").asString()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}.+");
        assertThat(json.path("@version").asString()).isEqualTo("1");
        assertThat(json.path("message").asString()).isEqualTo("All retry attempts exhausted for CloudEvent id=evt-001");
        assertThat(json.path("logger_name").asString())
                .isEqualTo("org.openphc.tiberbu.cce.emitter.service.CollectorForwardingService");
        assertThat(json.path("thread_name").asString()).isEqualTo("http-nio-8080-exec-1");
        assertThat(json.path("level").asString()).isEqualTo("ERROR");
        assertThat(json.path("level_value").asInt()).isEqualTo(40000);
        assertThat(json.path("stack_trace").asString())
                .startsWith("java.lang.IllegalStateException: Collector returned 503");
        assertThat(json.path("correlationId").asString()).isEqualTo("corr-1");
        assertThat(json.path("source").asString()).isEqualTo("tiberbu");
        assertThat(json.path("eventType").asString()).isEqualTo("Consent");
        assertThat(json.path("subject").asString()).isEqualTo("KE-SHRP-0001");

        encoder.stop();
    }
}

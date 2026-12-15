package org.openphc.tiberbu.cce.emitter.adaptor;

import tools.jackson.databind.json.JsonMapper;
import ca.uhn.fhir.context.FhirContext;
import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openphc.tiberbu.cce.emitter.cloudevents.CloudEventEnvelopeBuilder;
import org.openphc.tiberbu.cce.emitter.cloudevents.EventIdGenerator;
import org.openphc.tiberbu.cce.emitter.config.EmitterProperties;
import org.openphc.tiberbu.cce.emitter.fhir.BundleEntryExtractor;
import org.openphc.tiberbu.cce.emitter.fhir.FacilityIdExtractor;
import org.openphc.tiberbu.cce.emitter.fhir.FhirResourceParser;
import org.openphc.tiberbu.cce.emitter.fhir.PatientIdExtractor;
import org.openphc.tiberbu.cce.emitter.filter.FacilityFilter;
import org.openphc.tiberbu.cce.emitter.filter.FacilityFilterProperties;
import org.openphc.tiberbu.cce.emitter.model.BundleEntryResult;
import org.openphc.tiberbu.cce.emitter.model.InboundRequest;
import org.openphc.tiberbu.cce.emitter.model.TransformationResult;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Covers {@link SourceAdaptorService}'s per-entry orchestration: parsing,
 * patient/facility extraction, the facility filter, and CloudEvent building —
 * using real collaborators throughout (all cheap, already unit-tested
 * individually), so this genuinely exercises the wiring between them, not
 * just SourceAdaptorService's own logic in isolation.
 *
 * <p>The central theme: entries are independent. A facility-filtered or
 * failed entry never prevents a sibling entry in the same bundle from being
 * adapted normally.
 */
class SourceAdaptorServiceTest {

    /**
     * The redactor as production runs it (enabled, default rules): envelope building and adaptor
     * routing must behave the same with redaction on.
     */
    private static org.openphc.tiberbu.cce.emitter.redaction.ClinicalDataRedactor productionRedactor() {
        return new org.openphc.tiberbu.cce.emitter.redaction.ClinicalDataRedactor(
                new org.openphc.tiberbu.cce.emitter.redaction.ClinicalDataRedactionProperties(true, null),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    }

    private static final String PATIENT_ID = "KE-SHRP-170CDF0A-1363-4972-B36A";
    private static final String ALLOWED_ORGANIZATION_ID = "0030";

    private SourceAdaptorService sourceAdaptorServiceWithAllowlist(String... allowedFacilityIds) {
        return new SourceAdaptorService(
                new BundleEntryExtractor(JsonMapper.builder().build()),
                new FhirResourceParser(FhirContext.forR4()),
                new PatientIdExtractor(),
                new FacilityIdExtractor(),
                new FacilityFilter(FacilityFilterProperties.of(List.of(allowedFacilityIds)), new SimpleMeterRegistry()),
                new CloudEventEnvelopeBuilder(new EventIdGenerator(), JsonMapper.builder().build(), productionRedactor()),
                JsonMapper.builder().build(),
                new EmitterProperties("tiberbu"));
    }

    private InboundRequest inboundRequestWithBody(String rawBody) {
        return InboundRequest.from(rawBody, null, "/inbound");
    }

    private static String envelope(String traceId, String... bundleEntriesJson) {
        return """
                {"meta":{"bundleId":"sample-evt-001","traceId":%s},
                 "resource":{"resourceType":"Bundle","type":"transaction","entry":[%s]}}"""
                .formatted(traceId == null ? "null" : "\"" + traceId + "\"", String.join(",", bundleEntriesJson));
    }

    private static final String PATIENT_ENTRY = """
            {"resource": {"resourceType": "Patient", "id": "%s", "gender": "male"}}""".formatted(PATIENT_ID);

    private static String consentEntry(String organizationId) {
        return """
                {"resource": {
                  "resourceType": "Consent", "id": "VCR-20260901-57098420", "status": "active",
                  "patient": {"reference": "Patient/%s"},
                  "organization": [{"reference": "Organization/%s"}]
                }}""".formatted(PATIENT_ID, organizationId);
    }

    private static String consentEntryWithFacilityDisplay(String organizationId, String facilityDisplayName) {
        return """
                {"resource": {
                  "resourceType": "Consent", "id": "VCR-20260901-57098420", "status": "active",
                  "patient": {"reference": "Patient/%s"},
                  "organization": [{"reference": "Organization/%s", "display": "%s"}]
                }}""".formatted(PATIENT_ID, organizationId, facilityDisplayName);
    }

    private static final String OBSERVATION_ENTRY = """
            {"resource": {"resourceType": "Observation", "id": "obs-001", "status": "final",
              "subject": {"reference": "Patient/%s"}}}""".formatted(PATIENT_ID);

    @Nested
    @DisplayName("no candidate entries")
    class NoCandidateEntries {

        @Test
        @DisplayName("a Patient-only bundle adapts to an empty list")
        void patientOnlyBundleAdaptsToEmptyList() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(envelope("trace-001", PATIENT_ENTRY)));

            assertThat(bundleEntryResults).isEmpty();
        }

        @Test
        @DisplayName("a non-JSON body adapts to an empty list")
        void nonJsonBodyAdaptsToEmptyList() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody("not json at all"));

            assertThat(bundleEntryResults).isEmpty();
        }
    }

    @Nested
    @DisplayName("successful adaptation")
    class SuccessfulAdaptation {

        @Test
        @DisplayName("a single candidate entry is ready to forward, with a correctly built CloudEvent")
        void singleCandidateEntryIsReadyToForward() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(envelope("trace-001", PATIENT_ENTRY, consentEntry(ALLOWED_ORGANIZATION_ID))));

            assertThat(bundleEntryResults).hasSize(1);
            BundleEntryResult bundleEntryResult = bundleEntryResults.get(0);
            assertThat(bundleEntryResult.isReadyToForward()).isTrue();
            assertThat(bundleEntryResult.bundleEntryIndex()).isEqualTo(1);
            assertThat(bundleEntryResult.cloudEventToForward().type()).isEqualTo("Consent");
            assertThat(bundleEntryResult.cloudEventToForward().subject()).isEqualTo(PATIENT_ID);
            assertThat(bundleEntryResult.cloudEventToForward().facilityid()).isEqualTo(ALLOWED_ORGANIZATION_ID);
            assertThat(bundleEntryResult.cloudEventToForward().source()).isEqualTo("tiberbu");
        }

        @Test
        @DisplayName("the organization reference's display field threads through to the CloudEvent's facilityname")
        void facilityDisplayNameThreadsThroughToTheCloudEvent() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(envelope("trace-001", PATIENT_ENTRY,
                            consentEntryWithFacilityDisplay(ALLOWED_ORGANIZATION_ID, "Kamiriithu Health Centre"))));

            assertThat(bundleEntryResults).hasSize(1);
            assertThat(bundleEntryResults.get(0).cloudEventToForward().facilityid()).isEqualTo(ALLOWED_ORGANIZATION_ID);
            assertThat(bundleEntryResults.get(0).cloudEventToForward().facilityname()).isEqualTo("Kamiriithu Health Centre");
        }

        @Test
        @DisplayName("correlationid is the envelope's meta.traceId")
        void correlationIdIsTheEnvelopeTraceId() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope("trace-001", PATIENT_ENTRY, consentEntry(ALLOWED_ORGANIZATION_ID), OBSERVATION_ENTRY)));

            assertThat(bundleEntryResults).extracting(result -> result.cloudEventToForward().correlationid())
                    .containsOnly("trace-001");
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {"", "   "})
        @DisplayName("an absent or blank meta.traceId falls back to a generated UUID, shared by every entry")
        void missingTraceIdFallsBackToAGeneratedUuid(String unusableTraceId) {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope(unusableTraceId, PATIENT_ENTRY, consentEntry(ALLOWED_ORGANIZATION_ID), OBSERVATION_ENTRY)));

            String firstCorrelationId = bundleEntryResults.get(0).cloudEventToForward().correlationid();
            assertThat(UUID.fromString(firstCorrelationId)).isNotNull();
            assertThat(bundleEntryResults.get(1).cloudEventToForward().correlationid()).isEqualTo(firstCorrelationId);
        }

        @Test
        @DisplayName("a meta.traceId longer than the Collector's 100-character column falls back to a generated UUID")
        void overlongTraceIdFallsBackToAGeneratedUuid() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            String correlationId = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                            envelope("t".repeat(101), PATIENT_ENTRY, consentEntry(ALLOWED_ORGANIZATION_ID))))
                    .get(0).cloudEventToForward().correlationid();

            assertThat(UUID.fromString(correlationId)).isNotNull();
        }

        @Test
        @DisplayName("the same entry re-sent in a new bundle (new meta.traceId) gets the same event id")
        void resentEntryUnderANewTraceIdGetsTheSameEventId() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            String firstId = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                            envelope("trace-001", PATIENT_ENTRY, consentEntry(ALLOWED_ORGANIZATION_ID))))
                    .get(0).cloudEventToForward().id();
            String resentId = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                            envelope("trace-002", PATIENT_ENTRY, consentEntry(ALLOWED_ORGANIZATION_ID))))
                    .get(0).cloudEventToForward().id();

            assertThat(resentId).isEqualTo(firstId);
        }

        @Test
        @DisplayName("multiple candidate entries all process independently, in bundle order")
        void multipleCandidateEntriesAdaptInBundleOrder() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope("trace-001", PATIENT_ENTRY, consentEntry(ALLOWED_ORGANIZATION_ID), OBSERVATION_ENTRY)));

            assertThat(bundleEntryResults).hasSize(2);
            assertThat(bundleEntryResults.get(0).cloudEventToForward().type()).isEqualTo("Consent");
            assertThat(bundleEntryResults.get(0).bundleEntryIndex()).isEqualTo(1);
            assertThat(bundleEntryResults.get(1).cloudEventToForward().type()).isEqualTo("Observation");
            assertThat(bundleEntryResults.get(1).bundleEntryIndex()).isEqualTo(2);
        }
    }

    /** A tibERbu-shaped Procedure: a Practitioner performer, optionally on behalf of an Organization, and a Location. */
    private static String procedureEntry(String onBehalfOfOrganizationId, String locationId) {
        String onBehalfOf = onBehalfOfOrganizationId == null ? ""
                : ", \"onBehalfOf\": {\"reference\": \"Organization/%s\"}".formatted(onBehalfOfOrganizationId);
        String location = locationId == null ? ""
                : "\"location\": {\"reference\": \"Location/%s\", \"display\": \"LIKONI SUBCOUNTY HOSPITAL\"},".formatted(locationId);
        return """
                {"resource": {
                  "resourceType": "Procedure", "id": "proc-001", "status": "completed",
                  "subject": {"reference": "Patient/%s"}, %s
                  "performer": [{"actor": {"reference": "Practitioner/KE-SHRPR-1F0D5853-2994-4BA4-935B"}%s}]
                }}""".formatted(PATIENT_ID, location, onBehalfOf);
    }

    private static final String KE_SHRF_ID = "KE-SHRF-5FF8CB67-ACDA-4705-AD03";
    private static final String LOCATION_FID = "FID-01-116951-6";

    @Nested
    @DisplayName("facility filter — Location FID next to the Organization KE-SHRF ID")
    class LocationFacilityFilter {

        @Test
        @DisplayName("a Procedure whose only facility is a Location outside the allowlist is SKIPPED")
        void locationOnlyProcedureOutsideAllowlistIsSkipped() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist("FID-14-120988-7");

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(envelope("trace-001", PATIENT_ENTRY, procedureEntry(null, LOCATION_FID))));

            assertThat(bundleEntryResults).hasSize(1);
            assertThat(bundleEntryResults.get(0).isReadyToForward()).isFalse();
            assertThat(bundleEntryResults.get(0).terminalResult().outcome()).isEqualTo(TransformationResult.OUTCOME_SKIPPED);
            assertThat(bundleEntryResults.get(0).terminalResult().reason()).contains(LOCATION_FID);
        }

        @Test
        @DisplayName("a Procedure is admitted on its Location FID; the CloudEvent facilityid stays the Organization")
        void admittedOnLocationFid() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist(LOCATION_FID);

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(envelope("trace-001", PATIENT_ENTRY, procedureEntry(KE_SHRF_ID, LOCATION_FID))));

            assertThat(bundleEntryResults).hasSize(1);
            assertThat(bundleEntryResults.get(0).isReadyToForward()).isTrue();
            assertThat(bundleEntryResults.get(0).cloudEventToForward().facilityid()).isEqualTo(KE_SHRF_ID);
        }

        @Test
        @DisplayName("a Procedure is admitted on its Organization KE-SHRF ID even when its Location is not listed")
        void admittedOnOrganizationId() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist(KE_SHRF_ID);

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(envelope("trace-001", PATIENT_ENTRY, procedureEntry(KE_SHRF_ID, LOCATION_FID))));

            assertThat(bundleEntryResults.get(0).isReadyToForward()).isTrue();
        }

        @Test
        @DisplayName("an entry naming no facility at all (Observation) still passes an active filter")
        void noFacilityStillPasses() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist(LOCATION_FID);

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(envelope("trace-001", PATIENT_ENTRY, OBSERVATION_ENTRY, procedureEntry(null, null))));

            assertThat(bundleEntryResults).hasSize(2);
            assertThat(bundleEntryResults).allMatch(BundleEntryResult::isReadyToForward);
        }
    }

    @Nested
    @DisplayName("facility filter denial — a normal, terminal SKIPPED outcome")
    class FacilityFilterDenial {

        @Test
        @DisplayName("a denied entry is terminal and SKIPPED, not ready to forward")
        void deniedEntryIsTerminalAndSkipped() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist(ALLOWED_ORGANIZATION_ID);
            String deniedOrganizationId = "9999";

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(envelope("trace-001", PATIENT_ENTRY, consentEntry(deniedOrganizationId))));

            assertThat(bundleEntryResults).hasSize(1);
            BundleEntryResult bundleEntryResult = bundleEntryResults.get(0);
            assertThat(bundleEntryResult.isReadyToForward()).isFalse();
            assertThat(bundleEntryResult.terminalResult().outcome()).isEqualTo(TransformationResult.OUTCOME_SKIPPED);
            assertThat(bundleEntryResult.terminalResult().patientSubject()).isEqualTo(PATIENT_ID);
            assertThat(bundleEntryResult.terminalResult().reason()).contains(deniedOrganizationId);
            assertThat(bundleEntryResult.failureCause()).isNull();
        }

        @Test
        @DisplayName("a denied entry never prevents a sibling entry in the same bundle from adapting normally")
        void deniedEntryDoesNotAffectSiblingEntries() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist(ALLOWED_ORGANIZATION_ID);

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope("trace-001", PATIENT_ENTRY, consentEntry("9999"), OBSERVATION_ENTRY)));

            assertThat(bundleEntryResults).hasSize(2);
            assertThat(bundleEntryResults.get(0).isReadyToForward()).isFalse();
            assertThat(bundleEntryResults.get(0).terminalResult().outcome()).isEqualTo(TransformationResult.OUTCOME_SKIPPED);
            assertThat(bundleEntryResults.get(1).isReadyToForward()).isTrue();
            assertThat(bundleEntryResults.get(1).cloudEventToForward().type()).isEqualTo("Observation");
        }
    }

    @Nested
    @DisplayName("adaptation failure — a terminal FAILED outcome")
    class AdaptationFailure {

        @Test
        @DisplayName("a resource with no usable patient reference is terminal and FAILED, with patientSubject unresolved")
        void missingPatientReferenceIsTerminalAndFailed() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();
            String observationWithNoSubject = """
                    {"resource": {"resourceType": "Observation", "id": "obs-002", "status": "final"}}""";

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(envelope("trace-001", PATIENT_ENTRY, observationWithNoSubject)));

            assertThat(bundleEntryResults).hasSize(1);
            BundleEntryResult bundleEntryResult = bundleEntryResults.get(0);
            assertThat(bundleEntryResult.isReadyToForward()).isFalse();
            assertThat(bundleEntryResult.terminalResult().outcome()).isEqualTo(TransformationResult.OUTCOME_FAILED);
            assertThat(bundleEntryResult.terminalResult().patientSubject()).isNull();
            assertThat(bundleEntryResult.terminalResult().resourceType()).isEqualTo("Observation");
            assertThat(bundleEntryResult.failureCause()).isNotNull();
        }

        @Test
        @DisplayName("a failed entry never prevents a sibling entry in the same bundle from adapting normally")
        void failedEntryDoesNotAffectSiblingEntries() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();
            String observationWithNoSubject = """
                    {"resource": {"resourceType": "Observation", "id": "obs-002", "status": "final"}}""";

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope("trace-001", PATIENT_ENTRY, observationWithNoSubject, consentEntry(ALLOWED_ORGANIZATION_ID))));

            assertThat(bundleEntryResults).hasSize(2);
            assertThat(bundleEntryResults.get(0).terminalResult().outcome()).isEqualTo(TransformationResult.OUTCOME_FAILED);
            assertThat(bundleEntryResults.get(1).isReadyToForward()).isTrue();
            assertThat(bundleEntryResults.get(1).cloudEventToForward().type()).isEqualTo("Consent");
        }
    }
}

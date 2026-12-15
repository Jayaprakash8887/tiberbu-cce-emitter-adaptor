package org.openphc.tiberbu.cce.emitter.filter;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.openphc.tiberbu.cce.emitter.exception.FacilityFilterRejectedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Enforces the facility allowlist configured in {@link FacilityFilterProperties}.
 *
 * <p>All the admission logic — inactive-filter passthrough, null/blank facility
 * passthrough, and the case-insensitive allowlist lookup itself — already
 * lives in {@link FacilityFilterProperties#isAnyFacilityAllowed(java.util.Collection)}. This
 * class adds exactly one thing on top: what happens on denial — incrementing
 * a Micrometer counter and throwing {@link FacilityFilterRejectedException},
 * which the caller ({@code InboundEventService}, E10) catches and turns into
 * a normal {@code 200 OK} with {@code status: "skipped"}. A denial here is
 * never an error; it is a normal, expected outcome for an out-of-allowlist
 * facility.
 *
 * <p>Example — allowlist {@code {"0030"}}, event facility {@code "9999"}:
 * {@code enforceFilter("9999", "tiberbu")} increments {@code
 * tiberbu.cce.emitter.entries.filtered} (tags {@code source=tiberbu},
 * {@code facility=9999}, {@code reason=NOT_IN_ALLOWLIST}) and throws {@link
 * FacilityFilterRejectedException}. The same allowlist with facility {@code
 * "0030"}, or a {@code null} facility (no facility context on the resource,
 * e.g. {@code Patient}), returns normally — nothing is counted.
 */
@Component
public class FacilityFilter {

    private static final Logger log = LoggerFactory.getLogger(FacilityFilter.class);

    private static final String FILTERED_ENTRIES_COUNTER_NAME = "tiberbu.cce.emitter.entries.filtered";
    private static final String NOT_IN_ALLOWLIST_REASON = "NOT_IN_ALLOWLIST";

    private final FacilityFilterProperties facilityFilterProperties;
    private final MeterRegistry meterRegistry;

    public FacilityFilter(FacilityFilterProperties facilityFilterProperties, MeterRegistry meterRegistry) {
        this.facilityFilterProperties = facilityFilterProperties;
        this.meterRegistry = meterRegistry;

        if (facilityFilterProperties.isActive()) {
            log.info("Facility filter: active — {} facility id(s) configured", facilityFilterProperties.ids().size());
        } else {
            log.info("Facility filter: inactive — no ids configured, all events pass through");
        }
    }

    /**
     * Admits or rejects one event based on its resolved facility ID — {@link
     * #enforceFilterOnAny(List, String)} with a single ID: passes when the filter is inactive,
     * the ID is {@code null}/blank, or the ID is allowlisted; otherwise the denial is
     * counted and thrown.
     *
     * @param facilityId the resolved facility ID for this event; may be {@code null}
     * @param sourceKey  the configured source system (e.g. {@code "tiberbu"}),
     *                   used only as a metric tag and in the exception
     * @throws FacilityFilterRejectedException when the facility ID is resolved
     *                                          but not in the allowlist
     */
    public void enforceFilter(String facilityId, String sourceKey) {
        enforceFilterOnAny(Arrays.asList(facilityId), sourceKey);
    }

    /**
     * Admits or rejects one event that names its facility by more than one ID — tibERbu sends
     * {@code Organization/KE-SHRF-...} and {@code Location/FID-...} for the same hospital, and
     * an allowlist may hold either form. Admitted when ANY of the IDs is allowlisted, or when
     * none is resolved at all (no facility context — the same pass as a {@code null} single ID).
     *
     * <p>On denial the counter's {@code facility} tag and the exception carry every resolved ID,
     * comma-separated in the given order (Organization first, then Location), e.g. {@code
     * "KE-SHRF-5FF8CB67-ACDA-4705-AD03,FID-01-116951-6"}.
     *
     * @param facilityIds the event's resolved facility IDs; {@code null}/blank entries are ignored
     * @param sourceKey   the configured source system, used as a metric tag and in the exception
     * @throws FacilityFilterRejectedException when at least one ID is resolved and none is allowlisted
     */
    public void enforceFilterOnAny(List<String> facilityIds, String sourceKey) {
        if (facilityFilterProperties.isAnyFacilityAllowed(facilityIds)) {
            return;
        }
        List<String> resolvedFacilityIds = new ArrayList<>();
        for (String facilityId : facilityIds) {
            if (facilityId != null && !facilityId.isBlank() && !resolvedFacilityIds.contains(facilityId)) {
                resolvedFacilityIds.add(facilityId);
            }
        }
        String deniedFacilityIds = String.join(",", resolvedFacilityIds);

        Counter.builder(FILTERED_ENTRIES_COUNTER_NAME)
                .tag("source", sourceKey)
                .tag("facility", deniedFacilityIds)
                .tag("reason", NOT_IN_ALLOWLIST_REASON)
                .register(meterRegistry)
                .increment();

        log.debug("Facility filter denied facilityId='{}' source='{}' reason={}",
                deniedFacilityIds, sourceKey, NOT_IN_ALLOWLIST_REASON);
        throw new FacilityFilterRejectedException(deniedFacilityIds, sourceKey, NOT_IN_ALLOWLIST_REASON);
    }
}

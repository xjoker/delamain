package com.zin.delamain.server.routes;

import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression test for P0-2: when warmup is in a terminal stopped state (CANCELLED, PARTIAL, ERROR),
 * {@link SearchRoutes#contentScanSkippedHint} must NOT claim the index is still warming/building.
 */
class SearchRoutesTerminalWarmupHintTest {

    private static final Set<SearchRoutes.SearchLocation> CODE_ONLY =
        EnumSet.of(SearchRoutes.SearchLocation.CODE);

    @Test
    void terminalWarmupStatesAreNeverReportedAsWarming() {
        for (String terminalPhase : new String[]{"CANCELLED", "PARTIAL", "ERROR"}) {
            Map<String, Object> status = new HashMap<>();
            status.put("phase", terminalPhase);
            status.put("running", false);
            status.put("warming_up", false);
            status.put("abort_reason", "per-package wall-time cap 120s exceeded");

            String hint = SearchRoutes.contentScanSkippedHint(
                200_000, CODE_ONLY, SearchRoutes.MatchMode.SUBSTRING, status);

            assertFalse(hint.toLowerCase().contains("still building"),
                "terminal phase " + terminalPhase + " must not claim index is still building: " + hint);
            assertFalse(hint.contains("Retry once get_index_stats"),
                "terminal phase " + terminalPhase + " must not advise passive retry: " + hint);
            assertTrue(hint.contains(terminalPhase),
                "hint must name terminal phase " + terminalPhase + ": " + hint);
            assertTrue(hint.contains("search_in=class"),
                "hint must guide caller to fast metadata search: " + hint);
        }
    }

    @Test
    void activeWarmupPhaseReportsStillBuilding() {
        Map<String, Object> status = new HashMap<>();
        status.put("phase", "PHASE1_DECOMPILE");
        status.put("running", true);
        status.put("warming_up", true);
        status.put("eta_seconds", 45L);

        String hint = SearchRoutes.contentScanSkippedHint(
            200_000, CODE_ONLY, SearchRoutes.MatchMode.SUBSTRING, status);

        assertTrue(hint.contains("still building"), "active warmup should report still building: " + hint);
        assertTrue(hint.contains("PHASE1_DECOMPILE"), "active warmup should include phase: " + hint);
        assertTrue(hint.contains("eta ~45s"), "active warmup should include eta: " + hint);
    }
}

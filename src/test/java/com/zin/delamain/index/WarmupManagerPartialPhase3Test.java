package com.zin.delamain.index;

import com.zin.delamain.core.HeadlessJadxWrapper;
import com.zin.delamain.utils.ClassCacheManager;
import com.zin.delamain.utils.JadxSearchLock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression test for P0-2: when Phase-1 decompilation hits its wall-time budget cap, warmup
 * must mark Phase-1 partial without setting global {@code cancelRequested}, so {@code PHASE3_GRAPH}
 * still builds {@link UsageGraphIndex} (preventing permanent {@code 503 Usage graph not ready})
 * and {@code getStatus()} never misreports terminal partial state as {@code warming}.
 */
class WarmupManagerPartialPhase3Test {

    @AfterEach
    void cleanup() {
        WarmupManager.resetWarmupTimeoutMsForTest();
        WarmupManager.cancel();
        long deadline = System.currentTimeMillis() + 5_000;
        while ((Boolean.TRUE.equals(WarmupManager.getStatus().get("running"))
                || WarmupManager.isShardBuildRunning()
                || WarmupManager.isUsePlacesHarvestRunning())
                && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(20); } catch (InterruptedException ignored) { break; }
        }
        WarmupManager.resetIdentityForReload();
        ClassCacheManager.resetForTests();
        WarmupManager.setIndexDir(new File(System.getProperty("java.io.tmpdir"), "delamain-index").toPath());
        if (JadxSearchLock.isBusy()) {
            JadxSearchLock.forceRelease("test cleanup");
        }
    }

    @Test
    void phase1TimeCapStillRunsPhase3GraphAndMarksWarmupPartial(@TempDir Path workDir) throws Exception {
        File apk = new File("test-harness/real/UnCrackable-Level1.apk");
        assertTrue(apk.exists(), "test APK must exist: " + apk.getAbsolutePath());

        Path indexDir = workDir.resolve("index-cache");
        WarmupManager.resetIdentityForReload();
        ClassCacheManager.resetForTests();
        WarmupManager.setIndexDir(indexDir);
        // 1ms wall-time cap forces Phase-1 to stop on time budget immediately.
        WarmupManager.setWarmupTimeoutMsForTest(1L);

        HeadlessJadxWrapper wrapper = new HeadlessJadxWrapper(List.of(apk), workDir.resolve("out").toFile(), 2);
        wrapper.load();
        try {
            Map<String, Object> startRes = WarmupManager.start(wrapper, false);
            assertEquals(Boolean.TRUE, startRes.get("started"));

            long deadline = System.currentTimeMillis() + 30_000;
            while (Boolean.TRUE.equals(WarmupManager.getStatus().get("running"))
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }

            Map<String, Object> status = WarmupManager.getStatus();
            assertEquals("PARTIAL", status.get("phase"),
                "time-capped Phase-1 must settle in PARTIAL, not CANCELLED or DONE: " + status);
            assertEquals(Boolean.TRUE, status.get("partial"));
            assertEquals(Boolean.TRUE, status.get("phase1_time_capped"));
            assertEquals(Boolean.FALSE, status.get("warming_up"),
                "terminal PARTIAL warmup must not report warming_up=true: " + status);
            assertTrue(UsageGraphIndex.isReady(),
                "PHASE3_GRAPH must still run after Phase-1 time cap so call_graph does not 503");

            @SuppressWarnings("unchecked")
            Map<String, String> caps = (Map<String, String>) status.get("capabilities");
            assertEquals("ready", caps.get("xref_class_level"),
                "xref_class_level must be ready after PHASE3_GRAPH: " + caps);
            assertNotEquals("warming", caps.get("code_search"),
                "code_search must not falsely report warming once warmup stopped in PARTIAL: " + caps);
            assertEquals("partial", caps.get("code_search"),
                "code_search should report partial when Phase-1 was time-capped: " + caps);

            CodeStore cs = WarmupManager.codeStore();
            assertFalse(cs != null && cs.isComplete(),
                "incomplete CodeStore must not be marked complete after Phase-1 time cap");
        } finally {
            wrapper.close();
        }
    }
}

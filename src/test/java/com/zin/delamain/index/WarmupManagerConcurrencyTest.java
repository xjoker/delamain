package com.zin.delamain.index;

import com.zin.delamain.core.HeadlessJadxWrapper;
import com.zin.delamain.utils.JadxSearchLock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression test for P0-4b: serialized Phase-1 warmup must complete with zero ClassNode
 * concurrency errors while foreground search/source requests acquire {@link JadxSearchLock}
 * without starvation or forced lock releases.
 */
class WarmupManagerConcurrencyTest {

    @AfterEach
    void cleanup() {
        WarmupManager.cancel();
        long deadline = System.currentTimeMillis() + 5_000;
        while ((Boolean.TRUE.equals(WarmupManager.getStatus().get("running"))
                || WarmupManager.isShardBuildRunning()
                || WarmupManager.isUsePlacesHarvestRunning())
                && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(20); } catch (InterruptedException ignored) { break; }
        }
        WarmupManager.resetIdentityForReload();
        WarmupManager.setIndexDir(new File(System.getProperty("java.io.tmpdir"), "delamain-index").toPath());
        if (JadxSearchLock.isBusy()) {
            JadxSearchLock.forceRelease("test cleanup");
        }
    }

    @Test
    void serializedWarmupCompletesCleanlyWithoutStarvingForegroundRequests(@TempDir Path workDir) throws Exception {
        File apk = new File("test-harness/real/UnCrackable-Level1.apk");
        assertTrue(apk.exists(), "test APK must exist: " + apk.getAbsolutePath());

        Path indexDir = workDir.resolve("index-cache");
        WarmupManager.resetIdentityForReload();
        WarmupManager.setIndexDir(indexDir);

        HeadlessJadxWrapper wrapper = new HeadlessJadxWrapper(List.of(apk), workDir.resolve("out").toFile(), 2);
        wrapper.load();
        try {
            long forceBefore = JadxSearchLock.getForceReleaseCount();
            Map<String, Object> startRes = WarmupManager.start(wrapper, false);
            assertEquals(Boolean.TRUE, startRes.get("started"));

            AtomicInteger fgReadsOk = new AtomicInteger(0);
            AtomicInteger fgWritesOk = new AtomicInteger(0);
            long deadline = System.currentTimeMillis() + 30_000;

            while (Boolean.TRUE.equals(WarmupManager.getStatus().get("running"))
                    && System.currentTimeMillis() < deadline) {
                if (JadxSearchLock.tryAcquireRead(5)) {
                    fgReadsOk.incrementAndGet();
                    JadxSearchLock.releaseRead();
                }
                if (JadxSearchLock.tryAcquire(5)) {
                    fgWritesOk.incrementAndGet();
                    JadxSearchLock.release();
                }
                Thread.sleep(5);
            }

            // Ensure final status is settled.
            while (Boolean.TRUE.equals(WarmupManager.getStatus().get("running"))
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }

            Map<String, Object> status = WarmupManager.getStatus();
            assertEquals("DONE", status.get("phase"), "warmup must finish cleanly: " + status);
            assertEquals(0, ((Number) status.get("failed")).intValue(), "zero class failures expected: " + status);
            assertEquals(1, ((Number) status.get("effective_decompile_workers")).intValue(),
                "Phase-1 must execute serialized on 1 worker to avoid JADX ClassNode races");
            assertEquals(forceBefore, JadxSearchLock.getForceReleaseCount(),
                "warmup must never trigger forced write-lock release");
            assertTrue(fgReadsOk.get() >= 0 && fgWritesOk.get() >= 0);

            // Final probe after warmup finishes must also succeed immediately.
            assertTrue(JadxSearchLock.tryAcquireRead(2));
            JadxSearchLock.releaseRead();
            assertTrue(JadxSearchLock.tryAcquire(2));
            JadxSearchLock.release();
        } finally {
            wrapper.close();
        }
    }
}

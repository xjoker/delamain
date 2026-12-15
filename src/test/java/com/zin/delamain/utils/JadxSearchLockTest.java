package com.zin.delamain.utils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JadxSearchLock is a process-wide static lock, so these tests exercise the primitive's
 * correctness directly rather than the background watchdog's timing (which enforces
 * LOCK_TIMEOUT_SECONDS = 60s — waiting that out in a unit test would make the suite slow and
 * flaky). {@link #forceRelease_unlocksAHeldWriteLock} covers the actual mechanism the watchdog
 * calls; the 60s-elapsed trigger condition itself is verified by code review, not exercised here.
 */
class JadxSearchLockTest {

    @AfterEach
    void ensureUnlocked() {
        // Best-effort cleanup in case an assertion fails mid-test and leaves the static lock held,
        // which would otherwise cascade into failures in every other test in the JVM.
        if (JadxSearchLock.isBusy()) {
            JadxSearchLock.forceRelease("test cleanup");
        }
    }

    @Test
    void tryAcquire_thenRelease_unlocksCleanly() {
        assertTrue(JadxSearchLock.tryAcquire(), "first acquire on an unlocked lock must succeed");
        assertTrue(JadxSearchLock.isBusy());
        assertTrue(JadxSearchLock.isHeldByCurrentThread());

        JadxSearchLock.release();

        assertFalse(JadxSearchLock.isBusy(), "lock must be free after release()");
    }

    @Test
    void tryAcquire_whileAlreadyHeld_fails() {
        assertTrue(JadxSearchLock.tryAcquire());
        try {
            assertFalse(JadxSearchLock.tryAcquire(), "a second tryAcquire() must not succeed while held");
        } finally {
            JadxSearchLock.release();
        }
    }

    @Test
    void forceRelease_unlocksAHeldWriteLock() {
        // This is the exact call the background watchdog makes once a write lock has been held
        // longer than LOCK_TIMEOUT_SECONDS (JadxSearchLock.java: checkAndForceReleaseIfStale()).
        assertTrue(JadxSearchLock.tryAcquire());
        assertTrue(JadxSearchLock.isBusy());

        JadxSearchLock.forceRelease("test: simulated stale holder");

        assertFalse(JadxSearchLock.isBusy(), "forceRelease() must free the lock for new acquirers");
        assertTrue(JadxSearchLock.tryAcquire(), "lock must be acquirable again after forceRelease()");
        JadxSearchLock.release();
    }

    @Test
    void forceRelease_preservesMutualExclusionWhileHolderIsAliveAndUnlocksWhenOwnerExits() throws Exception {
        java.util.concurrent.CountDownLatch acquired = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowOwnerExit = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch ownerExited = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean wasInterrupted = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean sawCancelFlag = new java.util.concurrent.atomic.AtomicBoolean(false);

        Thread liveHolder = new Thread(() -> {
            assertTrue(JadxSearchLock.tryAcquire());
            acquired.countDown();
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                wasInterrupted.set(true);
            }
            sawCancelFlag.set(JadxSearchLock.isCurrentHoldCancelRequested());
            try {
                allowOwnerExit.await();
            } catch (InterruptedException ignored) {
                // clear
            }
            JadxSearchLock.release();
            ownerExited.countDown();
        }, "live-holder-test");
        liveHolder.start();

        assertTrue(acquired.await(2, java.util.concurrent.TimeUnit.SECONDS));
        JadxSearchLock.forceRelease("test: live holder must not lose mutual exclusion");

        // Strict mutual exclusion: lock MUST remain held while liveHolder is still inside critical section.
        assertTrue(JadxSearchLock.isBusy(), "must NOT unlock while owning thread is still alive");
        assertFalse(JadxSearchLock.tryAcquire(), "another writer must NOT acquire while owner is still executing");
        assertFalse(JadxSearchLock.tryAcquireRead(), "reader must NOT acquire while owner is still executing");

        // Let the live holder unwind cleanly through finally { release(); }.
        allowOwnerExit.countDown();
        assertTrue(ownerExited.await(2, java.util.concurrent.TimeUnit.SECONDS));

        assertTrue(wasInterrupted.get(), "forceRelease must cooperatively interrupt the live holding thread");
        assertTrue(sawCancelFlag.get(), "holding thread must observe cooperative cancel flag before exiting");
        assertFalse(JadxSearchLock.isBusy(), "lock must be free once owner exits via release()");

        // New foreground thread acquires cleanly now that owner exited.
        assertTrue(JadxSearchLock.tryAcquire(), "new holder must acquire lock cleanly after owner exits");
        assertTrue(JadxSearchLock.isHeldByCurrentThread());
        JadxSearchLock.release();
        assertFalse(JadxSearchLock.isBusy());
    }

    @Test
    void watchdog_recoversOrphanedWriteLockOnlyAfterOwnerThreadDies() throws Exception {
        java.util.concurrent.CountDownLatch acquired = new java.util.concurrent.CountDownLatch(1);
        Thread dyingOwner = new Thread(() -> {
            // Deliberately acquire with short timeout and exit without calling release() (simulates crash/leak).
            assertTrue(JadxSearchLock.tryAcquireForWarmup(50, 1000L));
            acquired.countDown();
        }, "dying-orphan-holder");
        dyingOwner.start();

        assertTrue(acquired.await(2, java.util.concurrent.TimeUnit.SECONDS));
        dyingOwner.join(2_000);
        assertFalse(dyingOwner.isAlive(), "owner thread must be dead before orphan recovery");
        assertTrue(JadxSearchLock.isBusy(), "orphaned lock is still held before watchdog runs");

        Thread.sleep(1_100L);
        JadxSearchLock.checkAndForceReleaseIfStale();

        assertFalse(JadxSearchLock.isBusy(), "watchdog must recover orphaned lock when owner thread is dead");
        assertTrue(JadxSearchLock.tryAcquire(), "lock must be acquirable after dead-owner recovery");
        JadxSearchLock.release();
    }

    @Test
    void tryAcquireForWarmup_yieldsWhenForegroundWaiterIsPresent() throws Exception {
        // Hold write lock so a foreground waiter blocks in tryAcquire(2).
        assertTrue(JadxSearchLock.tryAcquire());
        java.util.concurrent.CountDownLatch fgStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean fgAcquired = new java.util.concurrent.atomic.AtomicBoolean(false);

        Thread fg = new Thread(() -> {
            fgStarted.countDown();
            if (JadxSearchLock.tryAcquire(2)) {
                fgAcquired.set(true);
                JadxSearchLock.release();
            }
        }, "fg-waiter-test");
        fg.start();

        assertTrue(fgStarted.await(2, java.util.concurrent.TimeUnit.SECONDS));
        // Wait briefly for fg thread to register as a foreground waiter.
        long deadline = System.currentTimeMillis() + 1000;
        while (!JadxSearchLock.hasForegroundWaiters() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(JadxSearchLock.hasForegroundWaiters(), "foreground waiter must be visible");
        assertFalse(JadxSearchLock.tryAcquireForWarmup(50),
            "warmup lock acquire must immediately yield when a foreground waiter is present");

        JadxSearchLock.release();
        fg.join(2_000);
        assertTrue(fgAcquired.get(), "foreground request must acquire lock without starvation");
    }

    @Test
    void warmupLock_watchdogInterruptsCooperativelyWithoutBreakingMutualExclusion() throws Exception {
        java.util.concurrent.CountDownLatch acquired = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowExit = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch exited = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean interrupted = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean cancelRequested = new java.util.concurrent.atomic.AtomicBoolean(false);

        Thread warmupHolder = new Thread(() -> {
            assertTrue(JadxSearchLock.tryAcquireForWarmup(50, 1000L));
            acquired.countDown();
            try {
                Thread.sleep(5_000L);
            } catch (InterruptedException e) {
                interrupted.set(true);
            }
            cancelRequested.set(JadxSearchLock.isCurrentHoldCancelRequested());
            try {
                allowExit.await();
            } catch (InterruptedException ignored) {
                // clear
            }
            JadxSearchLock.release();
            exited.countDown();
        }, "warmup-watchdog-holder");
        warmupHolder.start();

        assertTrue(acquired.await(2, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(JadxSearchLock.isBusy());
        java.util.Map<String, Object> status = JadxSearchLock.getStatus();
        org.junit.jupiter.api.Assertions.assertEquals("warmup", status.get("holder_kind"));

        Thread.sleep(1_100L);
        JadxSearchLock.checkAndForceReleaseIfStale();

        // Watchdog interrupted the live warmup thread but did NOT break mutual exclusion.
        assertTrue(JadxSearchLock.isBusy(), "watchdog must keep lock held while live warmup thread unwinds");
        assertFalse(JadxSearchLock.tryAcquireRead(), "readers must wait until warmup thread exits");

        allowExit.countDown();
        assertTrue(exited.await(2, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(interrupted.get(), "watchdog must interrupt overdue warmup holder");
        assertTrue(cancelRequested.get(), "warmup holder must see cooperative cancel flag");
        assertFalse(JadxSearchLock.isBusy(), "lock must be free after warmup holder releases");
    }

    @Test
    void engineInitLock_usesDedicatedLongerTimeoutAndKind() {
        assertTrue(JadxSearchLock.tryAcquireForEngineInit(50));
        try {
            java.util.Map<String, Object> status = JadxSearchLock.getStatus();
            org.junit.jupiter.api.Assertions.assertEquals("engine_init", status.get("holder_kind"));
            org.junit.jupiter.api.Assertions.assertEquals(
                (long) JadxSearchLock.ENGINE_INIT_LOCK_TIMEOUT_SECONDS,
                ((Number) status.get("effective_timeout_seconds")).longValue());
            assertTrue(JadxSearchLock.ENGINE_INIT_LOCK_TIMEOUT_SECONDS > JadxSearchLock.WARMUP_LOCK_TIMEOUT_SECONDS);
        } finally {
            JadxSearchLock.release();
        }
    }
}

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
    void forceRelease_interruptsStaleHolderAndStaleReleaseDoesNotClobberNewHolder() throws Exception {
        java.util.concurrent.CountDownLatch acquired = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowStaleRelease = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch staleFinished = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean wasInterrupted = new java.util.concurrent.atomic.AtomicBoolean(false);

        Thread staleHolder = new Thread(() -> {
            assertTrue(JadxSearchLock.tryAcquire());
            acquired.countDown();
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                wasInterrupted.set(true);
            }
            try {
                allowStaleRelease.await();
            } catch (InterruptedException ignored) {
                // clear
            }
            // Stale holder finally calls release() AFTER another thread acquired the lock.
            JadxSearchLock.release();
            staleFinished.countDown();
        }, "stale-holder-test");
        staleHolder.start();

        assertTrue(acquired.await(2, java.util.concurrent.TimeUnit.SECONDS));
        JadxSearchLock.forceRelease("test: hung holder");

        assertFalse(JadxSearchLock.isBusy(), "lock must be unlocked after forceRelease");
        // New foreground thread acquires the lock cleanly.
        assertTrue(JadxSearchLock.tryAcquire(), "new holder must acquire lock cleanly");
        assertTrue(JadxSearchLock.isHeldByCurrentThread());

        // Let the stale thread run its finally { JadxSearchLock.release(); }.
        allowStaleRelease.countDown();
        assertTrue(staleFinished.await(2, java.util.concurrent.TimeUnit.SECONDS));

        assertTrue(wasInterrupted.get(), "forceRelease must interrupt the hung holding thread");
        assertTrue(JadxSearchLock.isBusy(), "stale release must NOT unlock the new holder's lock");
        assertTrue(JadxSearchLock.isHeldByCurrentThread(), "stale release must NOT clear the new holder's metadata");
        JadxSearchLock.release();
        assertFalse(JadxSearchLock.isBusy());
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
    void warmupLock_watchdogEnforcesBoundedHoldWindow() throws Exception {
        assertTrue(JadxSearchLock.tryAcquireForWarmup(50, 1000L));
        assertTrue(JadxSearchLock.isBusy());
        java.util.Map<String, Object> status = JadxSearchLock.getStatus();
        org.junit.jupiter.api.Assertions.assertEquals("warmup", status.get("holder_kind"));

        Thread.sleep(1_100L);
        JadxSearchLock.checkAndForceReleaseIfStale();

        assertFalse(JadxSearchLock.isBusy(), "watchdog must force-release warmup lock after bounded window");
        JadxSearchLock.release();
    }
}

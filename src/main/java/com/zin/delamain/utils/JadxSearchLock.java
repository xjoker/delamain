package com.zin.delamain.utils;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.StampedLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Global lock for JADX search and decompilation operations.
 *
 * <p>Provides foreground-priority acquisition ({@link #tryAcquire}, {@link #tryAcquireRead})
 * alongside low-priority bounded-window background warmup acquisition
 * ({@link #tryAcquireForWarmup}), so serialized warmup never races on JADX {@code ClassNode}
 * state and never starves foreground search/source requests.</p>
 */
public final class JadxSearchLock {

    private static final Logger logger = LoggerFactory.getLogger(JadxSearchLock.class);

    private static final StampedLock STAMPED_LOCK = new StampedLock();
    private static final Object META_LOCK = new Object();
    private static final ThreadLocal<Long> writeStampTL = new ThreadLocal<>();
    private static final ThreadLocal<Long> writeGenTL = new ThreadLocal<>();
    private static final ThreadLocal<Long> readStampTL = new ThreadLocal<>();
    private static final AtomicLong currentWriteStamp = new AtomicLong(0);
    private static final AtomicLong currentGeneration = new AtomicLong(0);
    private static final AtomicLong canceledGeneration = new AtomicLong(0);
    private static final AtomicLong lastInterruptTimeMs = new AtomicLong(0);
    private static final AtomicLong lockAcquireTime = new AtomicLong(0);
    private static final AtomicLong lockTimeoutMillis = new AtomicLong(60_000L);
    private static final AtomicReference<Thread> holdingThread = new AtomicReference<>(null);
    private static final AtomicReference<String> holderKind = new AtomicReference<>(null);
    private static final AtomicInteger foregroundWaiters = new AtomicInteger(0);
    private static final AtomicLong forceReleaseCount = new AtomicLong(0);
    private static final AtomicLong watchdogInterruptCount = new AtomicLong(0);

    public static final int RETRY_AFTER_SECONDS = 10;
    public static final int LOCK_TIMEOUT_SECONDS = 60;
    public static final int WARMUP_LOCK_TIMEOUT_SECONDS = 15;
    public static final int ENGINE_INIT_LOCK_TIMEOUT_SECONDS = 90;

    private static final int WATCHDOG_POLL_SECONDS = 2;
    private static final long WATCHDOG_INTERRUPT_INTERVAL_MS = 5_000L;
    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "jadx-searchlock-watchdog");
        t.setDaemon(true);
        return t;
    });

    static {
        WATCHDOG.scheduleWithFixedDelay(
            JadxSearchLock::checkAndForceReleaseIfStale, WATCHDOG_POLL_SECONDS, WATCHDOG_POLL_SECONDS,
            TimeUnit.SECONDS);
    }

    static void checkAndForceReleaseIfStale() {
        try {
            synchronized (META_LOCK) {
                long acquireTime = lockAcquireTime.get();
                if (acquireTime == 0 || !STAMPED_LOCK.isWriteLocked()) {
                    return;
                }
                long now = System.currentTimeMillis();
                long heldMs = now - acquireTime;
                long timeoutMs = lockTimeoutMillis.get();
                if (heldMs < timeoutMs) {
                    return;
                }
                Thread staleThread = holdingThread.get();
                String holder = staleThread != null ? staleThread.getName() : "unknown";
                String kind = holderKind.get();
                String reason = "watchdog: write lock held " + (heldMs / 1000) + "s (timeout "
                    + (timeoutMs / 1000) + "s, kind=" + (kind != null ? kind : "unknown")
                    + "), holder=[" + holder + "]";
                if (staleThread != null && staleThread.isAlive()) {
                    long gen = currentGeneration.get();
                    boolean firstForGen = canceledGeneration.get() != gen;
                    long prevInterrupt = lastInterruptTimeMs.get();
                    if (firstForGen || (now - prevInterrupt) >= WATCHDOG_INTERRUPT_INTERVAL_MS) {
                        canceledGeneration.set(gen);
                        lastInterruptTimeMs.set(now);
                        watchdogInterruptCount.incrementAndGet();
                        logger.warn("[JAI] Cooperatively interrupting write-lock holder (held {}s, kind={}, holder=[{}]): {}; "
                            + "keeping lock held to preserve mutual exclusion until owner exits",
                            heldMs / 1000, kind != null ? kind : "unknown", holder, reason);
                        staleThread.interrupt();
                    }
                } else {
                    recoverOrphanedWriteLockLocked(reason);
                }
            }
        } catch (Exception e) {
            logger.error("[JAI] JadxSearchLock watchdog check failed", e);
        }
    }

    private JadxSearchLock() {}

    private static void recordWriteAcquire(long stamp, String kind, long maxHoldMillis) {
        synchronized (META_LOCK) {
            long gen = currentGeneration.incrementAndGet();
            writeStampTL.set(stamp);
            writeGenTL.set(gen);
            currentWriteStamp.set(stamp);
            lockTimeoutMillis.set(Math.max(1000L, maxHoldMillis));
            lockAcquireTime.set(System.currentTimeMillis());
            holdingThread.set(Thread.currentThread());
            holderKind.set(kind);
            lastInterruptTimeMs.set(0L);
        }
    }

    public static boolean tryAcquire() {
        maybeSoftInterrupt();

        foregroundWaiters.incrementAndGet();
        try {
            long stamp = STAMPED_LOCK.tryWriteLock();
            if (stamp != 0L) {
                recordWriteAcquire(stamp, "foreground", LOCK_TIMEOUT_SECONDS * 1000L);
                return true;
            }
            return false;
        } finally {
            foregroundWaiters.decrementAndGet();
        }
    }

    public static boolean tryAcquire(int timeoutSeconds) {
        maybeSoftInterrupt();

        foregroundWaiters.incrementAndGet();
        try {
            long stamp = STAMPED_LOCK.tryWriteLock(timeoutSeconds, TimeUnit.SECONDS);
            if (stamp != 0L) {
                recordWriteAcquire(stamp, "foreground", LOCK_TIMEOUT_SECONDS * 1000L);
                return true;
            }
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            foregroundWaiters.decrementAndGet();
        }
    }

    /**
     * Low-priority write lock acquisition for background warmup tasks. Immediately yields
     * whenever any foreground search/decompile request is waiting, and enforces a tighter
     * per-window watchdog timeout ({@link #WARMUP_LOCK_TIMEOUT_SECONDS}).
     */
    public static boolean tryAcquireForWarmup(long timeoutMillis) {
        return tryAcquireForWarmup(timeoutMillis, WARMUP_LOCK_TIMEOUT_SECONDS * 1000L);
    }

    public static boolean tryAcquireForWarmup(long timeoutMillis, long maxHoldMillis) {
        return tryAcquireBackground(timeoutMillis, maxHoldMillis, "warmup");
    }

    /**
     * Low-priority write lock acquisition for one-time JADX engine initialization
     * ({@code ENGINE_INIT}). Uses a longer watchdog budget ({@link #ENGINE_INIT_LOCK_TIMEOUT_SECONDS})
     * because global type inference and cross-ref graph initialization routinely exceed the
     * per-class warmup budget on large APKs.
     */
    public static boolean tryAcquireForEngineInit(long timeoutMillis) {
        return tryAcquireForEngineInit(timeoutMillis, ENGINE_INIT_LOCK_TIMEOUT_SECONDS * 1000L);
    }

    public static boolean tryAcquireForEngineInit(long timeoutMillis, long maxHoldMillis) {
        return tryAcquireBackground(timeoutMillis, maxHoldMillis, "engine_init");
    }

    private static boolean tryAcquireBackground(long timeoutMillis, long maxHoldMillis, String kind) {
        if (foregroundWaiters.get() > 0) {
            return false;
        }
        try {
            long stamp = STAMPED_LOCK.tryWriteLock(Math.max(0L, timeoutMillis), TimeUnit.MILLISECONDS);
            if (stamp == 0L) {
                return false;
            }
            if (foregroundWaiters.get() > 0) {
                try {
                    STAMPED_LOCK.unlockWrite(stamp);
                } catch (IllegalMonitorStateException ignored) {
                    // already unlocked
                }
                return false;
            }
            recordWriteAcquire(stamp, kind, maxHoldMillis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public static boolean hasForegroundWaiters() {
        return foregroundWaiters.get() > 0;
    }

    public static int getForegroundWaiterCount() {
        return foregroundWaiters.get();
    }

    public static boolean isCurrentHoldCancelRequested() {
        Long gen = writeGenTL.get();
        return gen != null
            && holdingThread.get() == Thread.currentThread()
            && canceledGeneration.get() == gen;
    }

    public static void release() {
        Long stamp = writeStampTL.get();
        if (stamp != null && stamp != 0L) {
            writeStampTL.remove();
            writeGenTL.remove();
            synchronized (META_LOCK) {
                if (holdingThread.get() == Thread.currentThread()
                        && currentWriteStamp.compareAndSet(stamp, 0L)) {
                    holdingThread.set(null);
                    lockAcquireTime.set(0);
                    holderKind.set(null);
                    lastInterruptTimeMs.set(0L);
                    try {
                        STAMPED_LOCK.unlockWrite(stamp);
                    } catch (IllegalMonitorStateException e) {
                        logger.debug("release(): stamp no longer valid");
                    }
                } else {
                    logger.debug("release(): skipping unlock for non-owned or already-released stamp");
                }
            }
        }
    }

    /**
     * Requests release of the write lock.
     *
     * <p>Never breaks mutual exclusion while another living thread is still executing inside JADX:
     * if held by a different live thread, this marks the current lock generation as canceled and
     * interrupts the holding thread, leaving the lock held until the owner exits via
     * {@link #release()}. Only unlocks directly when called by the owning thread itself or when
     * the owning thread has already terminated (orphaned lock recovery).</p>
     */
    public static void forceRelease(String reason) {
        synchronized (META_LOCK) {
            if (!STAMPED_LOCK.isWriteLocked()) {
                return;
            }
            long heldSeconds = getLockHeldSeconds();
            Thread staleThread = holdingThread.get();
            String kind = holderKind.get();
            if (staleThread != null && staleThread != Thread.currentThread() && staleThread.isAlive()) {
                long gen = currentGeneration.get();
                canceledGeneration.set(gen);
                lastInterruptTimeMs.set(System.currentTimeMillis());
                watchdogInterruptCount.incrementAndGet();
                logger.warn("[JAI] Refusing unsafe cross-thread unlock while holder [{}] is still alive "
                    + "(held {}s, kind={}): {}; cooperatively interrupting owner instead",
                    staleThread.getName(), heldSeconds, kind != null ? kind : "unknown", reason);
                staleThread.interrupt();
                return;
            }
            if (staleThread == Thread.currentThread()) {
                writeStampTL.remove();
                writeGenTL.remove();
            }
            recoverOrphanedWriteLockLocked(reason);
        }
    }

    private static void recoverOrphanedWriteLockLocked(String reason) {
        long heldSeconds = getLockHeldSeconds();
        Thread staleThread = holdingThread.getAndSet(null);
        String kind = holderKind.getAndSet(null);
        currentWriteStamp.set(0L);
        lockAcquireTime.set(0);
        lastInterruptTimeMs.set(0L);
        logger.warn("[JAI] Recovering write lock (held {}s, kind={}, holder=[{}], alive={}): {}",
            heldSeconds, kind != null ? kind : "unknown",
            staleThread != null ? staleThread.getName() : "unknown",
            staleThread != null && staleThread.isAlive(), reason);
        boolean released = STAMPED_LOCK.tryUnlockWrite();
        if (released) {
            forceReleaseCount.incrementAndGet();
        }
        logger.warn("[JAI] Write lock recovery result: lock_was_held={}", released);
    }

    public static boolean tryAcquireRead() {
        foregroundWaiters.incrementAndGet();
        try {
            long stamp = STAMPED_LOCK.tryReadLock();
            if (stamp != 0L) {
                readStampTL.set(stamp);
                return true;
            }
            return false;
        } finally {
            foregroundWaiters.decrementAndGet();
        }
    }

    public static boolean tryAcquireRead(int timeoutSeconds) {
        foregroundWaiters.incrementAndGet();
        try {
            long stamp = STAMPED_LOCK.tryReadLock(timeoutSeconds, TimeUnit.SECONDS);
            if (stamp != 0L) {
                readStampTL.set(stamp);
                return true;
            }
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            foregroundWaiters.decrementAndGet();
        }
    }

    public static void releaseRead() {
        Long stamp = readStampTL.get();
        if (stamp != null && stamp != 0L) {
            readStampTL.remove();
            try {
                STAMPED_LOCK.unlockRead(stamp);
            } catch (IllegalMonitorStateException e) {
                logger.debug("releaseRead(): stamp no longer valid");
            }
        }
    }

    public static boolean isBusy() {
        return STAMPED_LOCK.isWriteLocked();
    }

    public static boolean isHeldByCurrentThread() {
        return holdingThread.get() == Thread.currentThread();
    }

    public static long getLockHeldSeconds() {
        long acquireTime = lockAcquireTime.get();
        if (acquireTime == 0) {
            return 0;
        }
        return (System.currentTimeMillis() - acquireTime) / 1000;
    }

    public static int getReadLockCount() {
        return STAMPED_LOCK.getReadLockCount();
    }

    public static long getForceReleaseCount() {
        return forceReleaseCount.get();
    }

    public static long getWatchdogInterruptCount() {
        return watchdogInterruptCount.get();
    }

    public static java.util.Map<String, Object> getStatus() {
        java.util.Map<String, Object> status = new java.util.HashMap<>();
        boolean writeLocked = STAMPED_LOCK.isWriteLocked();
        status.put("write_locked", writeLocked);
        status.put("read_lock_count", STAMPED_LOCK.getReadLockCount());
        status.put("write_held_seconds", getLockHeldSeconds());
        status.put("timeout_seconds", LOCK_TIMEOUT_SECONDS);
        status.put("effective_timeout_seconds", lockTimeoutMillis.get() / 1000);
        status.put("locked", writeLocked);
        status.put("held_seconds", getLockHeldSeconds());
        status.put("foreground_waiters", foregroundWaiters.get());
        status.put("holder_kind", holderKind.get());
        status.put("force_release_count", forceReleaseCount.get());
        status.put("watchdog_interrupt_count", watchdogInterruptCount.get());
        status.put("cancel_requested", writeLocked && canceledGeneration.get() == currentGeneration.get() && currentGeneration.get() > 0);
        return status;
    }

    private static void maybeSoftInterrupt() {
        synchronized (META_LOCK) {
            long acquireTime = lockAcquireTime.get();
            if (acquireTime > 0 && STAMPED_LOCK.isWriteLocked()) {
                long now = System.currentTimeMillis();
                long heldMs = now - acquireTime;
                long timeoutMs = lockTimeoutMillis.get();
                if (heldMs >= timeoutMs) {
                    Thread staleThread = holdingThread.get();
                    if (staleThread != null && staleThread != Thread.currentThread() && staleThread.isAlive()) {
                        long gen = currentGeneration.get();
                        boolean firstForGen = canceledGeneration.get() != gen;
                        long prevInterrupt = lastInterruptTimeMs.get();
                        if (firstForGen || (now - prevInterrupt) >= WATCHDOG_INTERRUPT_INTERVAL_MS) {
                            canceledGeneration.set(gen);
                            lastInterruptTimeMs.set(now);
                            watchdogInterruptCount.incrementAndGet();
                            logger.warn("[JAI] Write lock held for {}s (timeout: {}s), cooperatively interrupting holding thread [{}]",
                                heldMs / 1000, timeoutMs / 1000, staleThread.getName());
                            staleThread.interrupt();
                        }
                    } else if (staleThread == null || !staleThread.isAlive()) {
                        recoverOrphanedWriteLockLocked("soft-interrupt recovery: dead holder");
                    }
                }
            }
        }
    }
}

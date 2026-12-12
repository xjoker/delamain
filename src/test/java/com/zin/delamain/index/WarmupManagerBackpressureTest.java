package com.zin.delamain.index;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class WarmupManagerBackpressureTest {
    @Test
    void ratioParsingDefaultsAndBounds() {
        assertEquals(0.78, WarmupManager.parseRatio(null, 0.78));
        assertEquals(0.78, WarmupManager.parseRatio("abc", 0.78));
        assertEquals(0.78, WarmupManager.parseRatio("1.5", 0.78));
        assertEquals(0.6, WarmupManager.parseRatio(" 0.6 ", 0.78));
    }

    @Test
    void timeoutParsingDefaultsAndZero() {
        assertEquals(120L, WarmupManager.parsePositiveLong("", 120L));
        assertEquals(120L, WarmupManager.parsePositiveLong("-5", 120L));
        assertEquals(0L, WarmupManager.parsePositiveLong("0", 120L));
        assertEquals(30L, WarmupManager.parsePositiveLong("30", 120L));
    }

    @Test
    void heapRatioIsSane() {
        double r = WarmupManager.heapUsageRatio();
        assertTrue(r >= 0.0 && r <= 1.5);
    }
}

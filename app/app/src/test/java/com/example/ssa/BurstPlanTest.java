// SPDX-License-Identifier: MIT
package com.example.ssa;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.time.Instant;

import org.junit.Test;

public class BurstPlanTest {

    @Test
    public void frameNameIsZeroPaddedFromOne() {
        assertEquals("sun_001", BurstPlan.frameName("sun", 1));
        assertEquals("sun_120", BurstPlan.frameName("sun", 120));
        assertEquals("Documents/FUKASIS-app/imgs/sun_007/", BurstPlan.frameDir("sun", 7));
    }

    @Test
    public void waitsForTargetIntervalOrGoesImmediatelyWhenLate() {
        long s = 1_000_000_000L;
        // 前回 t=10 s に出し、いま 10.3 s、間隔 1 s → 700 ms 待つ
        assertEquals(700, BurstPlan.nextDelayMs(10 * s, 10 * s + 300_000_000L, s));
        // 保存に 1.4 s かかって間に合わなかった → すぐ次へ
        assertEquals(0, BurstPlan.nextDelayMs(10 * s, 11 * s + 400_000_000L, s));
        assertEquals(0, BurstPlan.nextDelayMs(10 * s, 11 * s, s));
    }

    @Test
    public void metadataLineKeepsExistingFormat() {
        Instant t = Instant.parse("2026-11-29T03:00:01.234567Z");
        String line = BurstPlan.metadataLine("sun_012", t, 100, -1.7f, 2_000_000L, "GBRG", "Pixel 8");
        // シーケンス撮影: "%s, %s,  ISO %d, fd %f, %d msec * %d , cfa %s, device %s"
        assertEquals("sun_012, 2026-11-29T03:00:01.234Z,  ISO 100, fd -1.700000, 2 msec * 1 , cfa GBRG, device Pixel 8",
                line);
    }

    @Test
    public void subMillisecondExposureIsWrittenAsDecimal() {
        assertEquals("100", BurstPlan.exposureMs(100_000_000L));
        assertEquals("0.5", BurstPlan.exposureMs(500_000L));
        assertEquals("0.0417", BurstPlan.exposureMs(41_660L));
        assertEquals("1.25", BurstPlan.exposureMs(1_250_000L));
    }

    @Test
    public void timesAreMeasuredFromStartButton() {
        Instant t0 = Instant.parse("2026-11-29T03:00:00Z");
        long t0Ns = 5_000_000_000L;
        long ts = t0Ns + 1_234_000_000L;
        assertEquals(1.234, BurstPlan.secondsSinceStart(t0Ns, ts), 1e-9);
        assertEquals(Instant.parse("2026-11-29T03:00:01.234Z"), BurstPlan.wallTime(t0, t0Ns, ts));
    }

    @Test
    public void validateRejectsLongExposureAndOutOfRangeValues() {
        assertNull(BurstPlan.validate("sun", 1, 120, 2_000_000L));
        assertNull(BurstPlan.validate("sun", 10, 300, 100_000_000L));
        assertNotNull(BurstPlan.validate("", 1, 120, 2_000_000L));
        assertNotNull(BurstPlan.validate("a/b", 1, 120, 2_000_000L));
        assertNotNull(BurstPlan.validate("sun", 0.5, 120, 2_000_000L));
        assertNotNull(BurstPlan.validate("sun", 11, 120, 2_000_000L));
        assertNotNull(BurstPlan.validate("sun", 1, 0, 2_000_000L));
        assertNotNull(BurstPlan.validate("sun", 1, 301, 2_000_000L));
        assertNotNull(BurstPlan.validate("sun", 1, 120, 200_000_000L)); // 長露出は使わない
    }

    @Test
    public void logRowHasMidExposureTimeAndFlag() {
        Instant t = Instant.parse("2026-11-29T03:00:01.5Z");
        String row = BurstPlan.logRow(2, "sun_002", t, 1.5, 1.02, 2_000_000L, 100, -1.7f, true, 123L);
        assertEquals("2,sun_002,2026-11-29T03:00:01.500Z,1.500000,1.501000,1.020000,2000000,100,-1.700000,yes,123\n",
                row);
        String first = BurstPlan.logRow(1, "sun_001", t, 0.48, Double.NaN, 2_000_000L, 100, -1.7f, true, 1L);
        assertTrue(first.contains(",0.481000,,2000000,"));
    }

    @Test
    public void sameConditionsDetectsChanges() {
        assertTrue(BurstPlan.sameConditions(2_000_000L, 100, -1.7f, 2_000_000L, 100, -1.7f));
        assertFalse(BurstPlan.sameConditions(2_000_000L, 100, -1.7f, 2_100_000L, 100, -1.7f));
        assertFalse(BurstPlan.sameConditions(2_000_000L, 100, -1.7f, 2_000_000L, 125, -1.7f));
        assertFalse(BurstPlan.sameConditions(2_000_000L, 100, -1.7f, 2_000_000L, 100, -1.6f));
    }
}

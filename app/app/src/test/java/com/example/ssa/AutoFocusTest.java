// SPDX-License-Identifier: MIT
package com.example.ssa;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class AutoFocusTest {

    // 縦の輝線 (幅 sigma のガウス) が 3 本写った画像. brightness で全体の明るさを変える
    private static int[] lines(int w, int h, double sigma, double brightness) {
        int[] argb = new int[w * h];
        double[] centers = { w * 0.25, w * 0.5, w * 0.8 };
        for (int x = 0; x < w; x++) {
            double v = 4; // 背景
            for (double c : centers) {
                // 線の光の総量は sigma によらず同じ (ピントを変えても光の量は変わらない)
                v += 600.0 / sigma * Math.exp(-0.5 * (x - c) * (x - c) / (sigma * sigma));
            }
            int g = (int) Math.min(255, Math.round(v * brightness));
            for (int y = 0; y < h; y++) {
                argb[y * w + x] = 0xff000000 | (g << 16) | (g << 8) | g;
            }
        }
        return argb;
    }

    @Test
    public void sharperLinesScoreHigher() {
        double prev = Double.POSITIVE_INFINITY;
        for (double sigma : new double[] { 2.5, 4, 6, 9, 14 }) {
            double s = AutoFocus.sharpness(lines(200, 20, sigma, 1.0), 200, 20);
            assertTrue("sigma " + sigma, s < prev);
            prev = s;
        }
    }

    @Test
    public void sharpnessIgnoresOverallBrightness() {
        double a = AutoFocus.sharpness(lines(200, 20, 5, 1.0), 200, 20);
        double b = AutoFocus.sharpness(lines(200, 20, 5, 0.4), 200, 20);
        assertEquals(a, b, a * 0.05);
    }

    @Test
    public void blackImageIsNaN() {
        assertTrue(Double.isNaN(AutoFocus.sharpness(new int[100], 10, 10)));
    }

    @Test
    public void sweepCoversBarRangeCoarseThenFine() {
        AutoFocus af = new AutoFocus(-300, 0);
        List<Integer> coarse = new ArrayList<>();
        while (coarse.size() < 16) {
            coarse.add(af.current());
            af.feed(-Math.abs(af.current() + 137)); // 一番シャープなのは fd -1.37
        }
        assertEquals(Integer.valueOf(-300), coarse.get(0));
        assertEquals(Integer.valueOf(0), coarse.get(15));
        assertEquals(20, coarse.get(1) - coarse.get(0));
        // 細かいスイープは粗いスイープの最大 (-140) の前後 0.2 を 0.02 刻み
        assertEquals(Integer.valueOf(-160), af.current());
        int fine = 0;
        while (af.feed(-Math.abs(af.current() + 137))) {
            fine++;
        }
        assertEquals(20, fine); // 21 か所
        assertTrue(af.isDone());
        assertEquals(37, af.measured());
        assertTrue(Math.abs(af.best() + 137) <= 1);
    }

    @Test
    public void fineSweepStaysInsideRange() {
        AutoFocus af = new AutoFocus(-300, 0);
        while (af.measured() < 16) {
            af.feed(af.current()); // 0 (無限遠) が一番
        }
        assertEquals(Integer.valueOf(-20), af.current());
        int last = af.current();
        while (af.feed(af.current())) {
            last = af.current();
        }
        assertEquals(0, last);
        assertEquals(Integer.valueOf(0), af.best());
    }

    @Test
    public void unevenRangeIncludesEnd() {
        List<Integer> s = AutoFocus.sweep(-250, 0, 20);
        assertEquals(Integer.valueOf(-250), s.get(0));
        assertEquals(Integer.valueOf(0), s.get(s.size() - 1));
    }

    @Test
    public void allNaNGivesNoAnswer() {
        AutoFocus af = new AutoFocus(-300, 0);
        while (af.feed(Double.NaN)) {
        }
        assertTrue(af.isDone());
        assertNull(af.best());
    }
}

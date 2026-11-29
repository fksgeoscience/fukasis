// SPDX-License-Identifier: MIT
package com.example.ssa;

import java.util.ArrayList;
import java.util.List;

// 自前のオートフォーカス (粗→細の 2 段階スイープ).
// 位置は fd バー (SeekBar) の目盛りの単位 (1 目盛り = fd 0.01) で扱う.
// 1. min - max を COARSE_STEP (fd 0.2) 刻みで測る
// 2. 一番シャープだった位置の前後 COARSE_STEP だけを FINE_STEP (fd 0.02) 刻みで測り直す
// 3. 細かいスイープで一番シャープだった位置が答え
// current() の位置で撮ったプレビューの評価値を feed() に渡し, true が返ったら current() をもう 1 回測る
public class AutoFocus {

    static final int COARSE_STEP = 20; // fd 0.2
    static final int FINE_STEP = 2; // fd 0.02

    private final int min;
    private final int max;
    private final List<Integer> coarse;
    private List<Integer> fine;
    private final List<Double> coarseScores = new ArrayList<>();
    private final List<Double> fineScores = new ArrayList<>();
    private boolean done = false;
    private Integer best = null;

    public AutoFocus(int min, int max) {
        this.min = Math.min(min, max);
        this.max = Math.max(min, max);
        this.coarse = sweep(this.min, this.max, COARSE_STEP);
    }

    // lo から hi まで step 刻み. 最後の 1 つが hi に届かなければ hi も足す
    static List<Integer> sweep(int lo, int hi, int step) {
        List<Integer> list = new ArrayList<>();
        for (int p = lo; p <= hi; p += step) {
            list.add(p);
        }
        if (list.get(list.size() - 1) != hi) {
            list.add(hi);
        }
        return list;
    }

    // 次に測る位置 (終わった後は答え. 答えが出なければ null)
    public Integer current() {
        if (done) {
            return best;
        }
        if (fine == null) {
            return coarse.get(coarseScores.size());
        }
        return fine.get(fineScores.size());
    }

    public boolean isDone() {
        return done;
    }

    // 答え. 終わっていないか, 評価値が 1 つも取れなかったら null
    public Integer best() {
        return done ? best : null;
    }

    // 測る位置の総数 (細かいスイープの数は粗いスイープが終わるまで分からないので見込み)
    public int total() {
        int fineCount = fine != null ? fine.size() : 2 * COARSE_STEP / FINE_STEP + 1;
        return coarse.size() + fineCount;
    }

    // 測り終わった数
    public int measured() {
        return coarseScores.size() + fineScores.size();
    }

    // current() での評価値 (大きいほどシャープ. 取れなかったら NaN). もう 1 つ測るなら true
    public boolean feed(double score) {
        if (done) {
            return false;
        }
        if (fine == null) {
            coarseScores.add(score);
            if (coarseScores.size() < coarse.size()) {
                return true;
            }
            int i = argMax(coarseScores);
            if (i < 0) {
                finish(null);
                return false;
            }
            int center = coarse.get(i);
            fine = sweep(Math.max(min, center - COARSE_STEP), Math.min(max, center + COARSE_STEP), FINE_STEP);
            return true;
        }
        fineScores.add(score);
        if (fineScores.size() < fine.size()) {
            return true;
        }
        int i = argMax(fineScores);
        finish(i < 0 ? null : fine.get(i));
        return false;
    }

    private void finish(Integer result) {
        best = result;
        done = true;
    }

    // NaN を除いた最大値の添字. 全部 NaN なら -1
    static int argMax(List<Double> scores) {
        int best = -1;
        for (int i = 0; i < scores.size(); i++) {
            double s = scores.get(i);
            if (Double.isNaN(s)) {
                continue;
            }
            if (best < 0 || s > scores.get(best)) {
                best = i;
            }
        }
        return best;
    }

    // シャープさの評価値: 隣り合う画素の明るさの差の二乗和 (勾配エネルギー) を, 明るさの合計の二乗で割ったもの.
    // argb は Bitmap.getPixels() の並び (w × h). 明るさは R + G + B.
    // ・輝線は焦点が合うほど細く鋭くなり, 縁の勾配が急になるので値が大きくなる
    // ・縦と横の両方の差を足すので, 輝線の向きやどの線が写っているかを知らなくてよい
    // ・ピントを変えても光の総量はほぼ変わらないので, 合計の二乗で割ると蛍光灯のちらつきや
    //   露出の違いによる明るさの変化が打ち消される
    // 画像が真っ暗 (合計が 0) なら NaN
    public static double sharpness(int[] argb, int w, int h) {
        if (w < 2 || h < 2 || argb.length < w * h) {
            return Double.NaN;
        }
        double energy = 0;
        double total = 0;
        int[] prevRow = new int[w];
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            int off = y * w;
            for (int x = 0; x < w; x++) {
                int c = argb[off + x];
                row[x] = ((c >> 16) & 0xff) + ((c >> 8) & 0xff) + (c & 0xff);
            }
            for (int x = 0; x < w; x++) {
                total += row[x];
                if (x > 0) {
                    double d = row[x] - row[x - 1];
                    energy += d * d;
                }
                if (y > 0) {
                    double d = row[x] - prevRow[x];
                    energy += d * d;
                }
            }
            int[] t = prevRow;
            prevRow = row;
            row = t;
        }
        if (total <= 0) {
            return Double.NaN;
        }
        return energy * (double) w * (double) h / (total * total);
    }
}

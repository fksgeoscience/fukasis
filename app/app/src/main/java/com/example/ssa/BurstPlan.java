// SPDX-License-Identifier: MIT
package com.example.ssa;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

/**
 * 連射撮影 (黒点推定用) の決まりごと。Android に依存しないので単体テストできる。
 *
 * - 1 枚ずつ別フォルダ imgs/&lt;name&gt;_001/ ... に保存し、スタックしない
 * - 各フォルダの中身は「1 枚だけのシーケンス撮影」と同じ (stacked.tif / stacked.jpg / metadata.csv)
 *   なので、既存の CSV 化 (CsvActivity) と暗電流引き (DarkActivity) にそのまま乗る
 * - 時刻は開始ボタンを押した瞬間を t=0 とし、各フレームの露光開始時刻をセンサーのタイムスタンプから求める
 */
public final class BurstPlan {

    public static final double MIN_INTERVAL_S = 1.0;
    public static final double MAX_INTERVAL_S = 10.0;
    public static final int MAX_FRAMES = 300;
    /** スタック前提の長露出は使わない。短露出側スライダーの上限 (100 ms) までに限る */
    public static final long MAX_EXPOSURE_NS = 100_000_000L;

    public static final String IMG_DIR = "Documents/FUKASIS-app/imgs/";
    public static final String LOG_DIR = "Documents/FUKASIS-app/burst/";

    private BurstPlan() {
    }

    /** 入力を確かめる。問題なければ null、あればユーザーに見せる文を返す */
    public static String validate(String name, double intervalS, int frames, long exposureNs) {
        if (name == null || name.trim().isEmpty()) {
            return "Please enter a name for the burst.";
        }
        if (name.contains("/")) {
            return "The name must not contain '/'.";
        }
        if (Double.isNaN(intervalS) || intervalS < MIN_INTERVAL_S || intervalS > MAX_INTERVAL_S) {
            return String.format(Locale.ROOT, "Burst interval must be %.0f to %.0f s.", MIN_INTERVAL_S, MAX_INTERVAL_S);
        }
        if (frames < 1 || frames > MAX_FRAMES) {
            return "Burst quantity must be 1 to " + MAX_FRAMES + ".";
        }
        if (exposureNs <= 0 || exposureNs > MAX_EXPOSURE_NS) {
            return "Burst needs a short exposure (100 ms or less). Turn off \"long\" and lower the exposure.";
        }
        return null;
    }

    /** フレームの名前 (= フォルダ名 = ヘッダーの名前欄)。連番は 1 から、3 桁 */
    public static String frameName(String base, int index) {
        return String.format(Locale.ROOT, "%s_%03d", base, index);
    }

    public static String frameDir(String base, int index) {
        return IMG_DIR + frameName(base, index) + "/";
    }

    /**
     * 次の撮影を出すまでの待ち時間 (ms)。前回の撮影を出した時刻 + 間隔を目標にし、
     * もう過ぎていれば 0 (すぐ次へ)。遅れを取り戻そうと詰めて撮ることはしない。
     */
    public static long nextDelayMs(long lastRequestNs, long nowNs, long intervalNs) {
        long waitNs = lastRequestNs + intervalNs - nowNs;
        if (waitNs <= 0) {
            return 0;
        }
        return (waitNs + 999_999L) / 1_000_000L;
    }

    /** 露出を ms で。整数ならそのまま (既存と同じ "100 msec")、1 ms 未満などは小数で ("0.5 msec") */
    public static String exposureMs(long exposureNs) {
        if (exposureNs % 1_000_000L == 0) {
            return Long.toString(exposureNs / 1_000_000L);
        }
        String s = String.format(Locale.ROOT, "%.4f", exposureNs / 1_000_000.0);
        s = s.replaceAll("0+$", "");
        if (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /**
     * metadata.csv の 1 行目。シーケンス撮影と同じ形
     * "名前, 時刻,  ISO n, fd f, e msec * 枚数 , cfa X, device Y" で、名前に連番、時刻にこのフレームの露光開始時刻、枚数は 1。
     */
    public static String metadataLine(String frameName, Instant exposureStart, int iso, float fd, long exposureNs,
            String cfaName, String device) {
        return String.format(Locale.US, "%s, %s,  ISO %d, fd %f, %s msec * %d , cfa %s, device %s", frameName,
                exposureStart.truncatedTo(ChronoUnit.MILLIS).toString(), iso, fd, exposureMs(exposureNs), 1, cfaName,
                device);
    }

    /** センサーのタイムスタンプ (ns) を、t=0 (開始ボタン) からの経過秒にする */
    public static double secondsSinceStart(long t0Ns, long timestampNs) {
        return (timestampNs - t0Ns) / 1e9;
    }

    /** センサーのタイムスタンプ (ns) を UTC の時刻にする */
    public static Instant wallTime(Instant t0Wall, long t0Ns, long timestampNs) {
        return t0Wall.plusNanos(timestampNs - t0Ns);
    }

    /** 撮影記録 (burst/&lt;name&gt;.csv) の先頭。# で始まる行は説明 */
    public static String logPreamble(String base, Instant t0Wall, double intervalS, int frames, int iso, float fd,
            long exposureNs, int zoom, String timestampSource) {
        return String.format(Locale.ROOT,
                "# burst %s, t0 %s, interval %s s, frames %d,  ISO %d, fd %f, %s msec, zoom %d, timestamp %s\n",
                base, t0Wall.toString(), trimNumber(intervalS), frames, iso, fd, exposureMs(exposureNs), zoom,
                timestampSource)
                + "frame,name,utc_exposure_start,t_start_s,t_mid_s,dt_prev_s,exposure_ns,iso,fd,same_as_first,sensor_timestamp_ns\n";
    }

    /** 撮影記録の 1 行。t_mid_s は露光の真ん中 (開始 + 露光/2) */
    public static String logRow(int index, String frameName, Instant exposureStart, double tStartS, double dtPrevS,
            long exposureNs, int iso, float fd, boolean sameAsFirst, long sensorTimestampNs) {
        double tMid = tStartS + exposureNs / 2e9;
        String dt = Double.isNaN(dtPrevS) ? "" : String.format(Locale.ROOT, "%.6f", dtPrevS);
        return String.format(Locale.ROOT, "%d,%s,%s,%.6f,%.6f,%s,%d,%d,%f,%s,%d\n", index, frameName,
                exposureStart.toString(), tStartS, tMid, dt, exposureNs, iso, fd, sameAsFirst ? "yes" : "NO",
                sensorTimestampNs);
    }

    /** 1 枚目と条件が同じか (露出・ISO・fd)。fd は端末の丸めを考えて 0.001 まで許す */
    public static boolean sameConditions(long expo1, int iso1, float fd1, long expo2, int iso2, float fd2) {
        return expo1 == expo2 && iso1 == iso2 && Math.abs(fd1 - fd2) < 1e-3f;
    }

    private static String trimNumber(double v) {
        if (v == Math.rint(v)) {
            return Long.toString((long) v);
        }
        return Double.toString(v);
    }
}

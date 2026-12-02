// SPDX-License-Identifier: MIT
// Copyright © 2026 Tsuyoshi Kobayashi(legrs4073)
package com.example.ssa;

import java.time.Instant;
import java.util.Locale;
import android.content.ContentUris;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.Rect;
import android.os.ParcelFileDescriptor;
import android.view.TextureView;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.net.Uri;
import android.util.Log;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Build;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.example.ssa.databinding.ActivityCapBinding;
import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
import android.hardware.camera2.params.BlackLevelPattern;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.content.ContentValues;
import android.content.ContentResolver;
import android.provider.MediaStore;
import java.io.OutputStream;
import android.database.Cursor;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import android.graphics.drawable.Drawable;
import android.util.TypedValue;
import androidx.core.content.ContextCompat;
import android.widget.ImageView;
import androidx.swiperefreshlayout.widget.CircularProgressDrawable;
import android.graphics.Color;
import android.graphics.Bitmap;

public class Cam {

    private static final String TAG = "Camera2Native";
    private CameraDevice camDev;
    private CaptureRequest.Builder capRequestBuilder;
    private CameraCaptureSession capSession;
    private CameraCharacteristics camCharacteristics;
    private CaptureRequest.Builder capSequenceBuilder;
    private SoundPool soundPool;
    int alarmSound;
    int shatterSound;
    private String camId = "0";
    private int expo, iso;
    private float fd;

    private int maxW, maxH;
    private float maxZoom; // 8.0
    private int zoomMode = 0; // いまのズーム. 0:noZoom 1:focus 2:pointing

    // 端末ごとの設定 (プレビューの見せ方・カラーフィルタ配列)
    private DeviceProfile profile;
    private int cfa = DeviceProfile.CFA_GBRG;

    private Activity activity;

    // Used to load the 'ssa' library on application startup.
    static {
        System.loadLibrary("ssa");
    }

    private TextureView tv1;
    private TextureView tv2;
    private ImageView captureStatusIcon;
    private TextView indicator;
    private ImageReader rawImgReader;
    // background thread
    private HandlerThread backgroundThread;
    private Handler backgroundHandler;

    private boolean doPreview;
    private volatile boolean isCapturing = false;
    private volatile boolean isOpening = false;

    private boolean focus_lock = false;

    private int sequenceLength = 1;
    private String sequenceName = "test";
    private int currentCount = 0;

    // 白飛びチェック
    private int whiteLevel = 0; // 0 なら不明 (チェックしない)
    private volatile boolean checkOnly = false; // 試し撮り中 (保存もスタックもしない)
    private int saturatedFrames = 0; // 今の capture sequence で白飛びしていた枚数
    private double blackLevel = 0;

    // 自動露出 (試し撮りを繰り返して露光時間を決める). 結果は UI スレッドで届く
    public interface AutoExposureListener {
        // 次の試し撮りを始めた
        void onAutoExposureShot(long ns);

        // 終わった. outcome が null なら失敗か中断 (露光時間は変えない)
        void onAutoExposureFinished(AutoExposure.Outcome outcome, long ns, double fill);
    }

    private volatile AutoExposure metering; // 測っていないときは null
    private volatile boolean meteringCancelled = false;
    private AutoExposureListener meteringListener;
    private int meteringIso;
    private float meteringFd;

    // 自前のオートフォーカス (fd を粗→細の 2 段階でスイープし, プレビューの輝線が一番シャープな fd を探す).
    // 撮影はせず, プレビューのまま LENS_FOCUS_DISTANCE だけを変える. 結果は UI スレッドで届く
    public interface AutoFocusListener {
        // 次の位置 (fd バーの目盛り) を測り始めた. done 個目 / total 個中
        void onAutoFocusStep(int position, int done, int total);

        // 終わった. best が null なら失敗か中断 (fd は始める前の値に戻してある)
        void onAutoFocusFinished(Integer best);
    }

    // レンズが止まったと報告されたフレームを何枚待ってからプレビューを取り込むか
    // (1 枚目は露光の途中でレンズが動いていたかもしれないので 2 枚)
    private static final int FOCUS_STABLE_FRAMES = 2;
    // 1 つの位置で待つ上限 (これに露光時間の 3 倍を足す). 過ぎたらそのまま取り込む
    private static final long FOCUS_STEP_TIMEOUT_MS = 2000;

    private volatile AutoFocus focusing; // 測っていないときは null
    private volatile boolean focusCancelled = false;
    private AutoFocusListener focusListener;
    private Float focusStartFd; // 始める前の fd (失敗・中断のときに戻す)
    private int focusTag = 0; // 今の位置のプレビュー要求に付ける目印
    private int focusStableFrames = 0;
    private boolean focusGrabbing = false;

    // constructor
    public Cam(Activity activity, String camId, SoundPool soundPool, int alarmSound, int shatterSound) {
        this.activity = activity;
        this.camId = camId;
        this.profile = DeviceProfiles.current(activity);
        this.cfa = DeviceProfiles.cfa(activity);
        this.soundPool = soundPool;
        this.alarmSound = alarmSound;
        this.shatterSound = shatterSound;
        this.doPreview = false;
    }

    public Cam(Activity activity, String camId, SoundPool soundPool, int alarmSound, int shatterSound, TextureView tv1,
            TextureView tv2) {
        this.activity = activity;
        this.camId = camId;
        this.profile = DeviceProfiles.current(activity);
        this.cfa = DeviceProfiles.cfa(activity);
        this.soundPool = soundPool;
        this.alarmSound = alarmSound;
        this.shatterSound = shatterSound;
        this.tv1 = tv1;
        this.tv2 = tv2;
        this.doPreview = true;
    }

    public Cam(Activity activity, String camId, SoundPool soundPool, int alarmSound, int shatterSound, TextureView tv1,
            TextureView tv2, ImageView captureStatusIcon) {
        this(activity, camId, soundPool, alarmSound, shatterSound, tv1, tv2);
        this.captureStatusIcon = captureStatusIcon;
    }

    // path(RELATIVE_PATH) 下の name というファイルを探す. 無ければ null
    public static Uri findUri(ContentResolver resolver, String path, String name) {
        Uri collection = MediaStore.Files.getContentUri("external");
        String selection = MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH
                + "=?";
        String[] selectionArgs = new String[] { name, path };

        try (Cursor cursor = resolver.query(
                collection,
                new String[] { MediaStore.MediaColumns._ID },
                selection,
                selectionArgs,
                null)) {
            if (cursor != null && cursor.moveToFirst()) {
                long id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID));
                // exists
                return ContentUris.withAppendedId(collection, id);
            }
        }
        return null;
    }

    // 書き込みが終わったファイルを確定する. 失敗していたら中途半端なファイルを残さないよう消す
    public static void finishOutput(ContentResolver resolver, Uri uri, ContentValues values, boolean succeeded) {
        if (succeeded) {
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
        } else {
            resolver.delete(uri, null, null);
        }
    }

    // 既存ファイルを上書きする場合は "wt" で開くこと ("w" だと切り詰められず古い内容が末尾に残る)
    public static Uri getUri(Activity activity, String path, String name, String type, ContentResolver resolver,
            ContentValues values) {
        Uri uri = findUri(resolver, path, name);

        if (uri == null) {
            // does not exist
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, type);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, path);
            uri = activity.getContentResolver().insert(MediaStore.Files.getContentUri("external"), values);
        }
        return uri;
    }

    private void setup() {
        // onResume / onSurfaceTextureAvailable の両方から呼ばれるので二重に開かないようにする
        if (camDev != null || isOpening) {
            return;
        }
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        if (backgroundHandler == null) {
            startBackgroundThread();
        }
        CameraManager manager = (CameraManager) activity.getSystemService(Context.CAMERA_SERVICE);
        try {

            camCharacteristics = manager.getCameraCharacteristics(camId);
            StreamConfigurationMap map = camCharacteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Float maxDigitalZoom = camCharacteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            maxZoom = maxDigitalZoom != null ? maxDigitalZoom : 1.0f;
            Log.d("a", "maxzoom :" + maxZoom); // 8.0
            Size[] rawSizes = map != null ? map.getOutputSizes(ImageFormat.RAW_SENSOR) : null;
            if (rawSizes == null || rawSizes.length == 0) {
                postError("このカメラは RAW 撮影に対応していません");
                return;
            }
            Size largestRaw = rawSizes[0];
            for (Size s : rawSizes) {
                if (s.getWidth() * s.getHeight() > largestRaw.getWidth() * largestRaw.getHeight())
                    largestRaw = s;
            }
            maxW = largestRaw.getWidth();
            maxH = largestRaw.getHeight();
            Integer white = camCharacteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
            whiteLevel = (white != null) ? white : 0;
            BlackLevelPattern black = camCharacteristics.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
            blackLevel = 0;
            if (black != null) {
                blackLevel = (black.getOffsetForIndex(0, 0) + black.getOffsetForIndex(1, 0)
                        + black.getOffsetForIndex(0, 1) + black.getOffsetForIndex(1, 1)) / 4.0;
            }
            rawImgReader = ImageReader.newInstance(maxW, maxH, ImageFormat.RAW_SENSOR, 2);
            rawImgReader.setOnImageAvailableListener(onRawImageAvailableListener, backgroundHandler);

            openCam();
        } catch (CameraAccessException e) {
            e.printStackTrace();
        }
    }

    public void setupCam() {
        if (tv1.isAvailable() && tv2.isAvailable()) {
            setup();
        } else {
            setTextureListener(tv1);
            setTextureListener(tv2);
        }
    }

    public void openCam() {
        Log.v("a", "opencam()");
        try {
            CameraManager manager = (CameraManager) activity.getSystemService(Context.CAMERA_SERVICE);
            isOpening = true;
            manager.openCamera(camId, stateCallback, backgroundHandler);
        } catch (SecurityException e) {
            isOpening = false;
            e.printStackTrace();
        } catch (Exception e) {
            isOpening = false;
            e.printStackTrace();
        }
    }

    public boolean isCapturing() {
        return isCapturing;
    }

    public void closeCam() {
        Log.v("a", "closeCam()");
        // 連射中に画面を離れたら、そこまでで打ち切る (撮れた分と記録は残す)
        abortBurst("interrupted (camera closed)");
        if (isCapturing) {
            // 撮影途中で画面を離れたらシーケンスは中断扱い
            isCapturing = false;
            postError("撮影が中断されました");
        }
        if (metering != null) {
            // 自動露出の途中で画面を離れたら中断扱い (プレビューはこの後閉じるので再開しない)
            final AutoExposureListener listener = meteringListener;
            metering = null;
            meteringListener = null;
            if (listener != null) {
                listener.onAutoExposureFinished(null, 0, 0);
            }
        }
        if (focusing != null) {
            // オートフォーカスの途中で画面を離れたら中断扱い (プレビューはこの後閉じるので戻さない)
            final AutoFocusListener listener = focusListener;
            focusing = null;
            focusListener = null;
            if (listener != null) {
                listener.onAutoFocusFinished(null);
            }
        }
        checkOnly = false;
        synchronized (this) {
            if (pendingImage != null) {
                pendingImage.close();
                pendingImage = null;
            }
            pendingResult = null;
        }
        if (capSession != null) {
            capSession.close();
            capSession = null;
        }
        if (camDev != null) {
            camDev.close();
            camDev = null;
        }
        if (rawImgReader != null) {
            rawImgReader.close();
            rawImgReader = null;
        }
    }

    public void createCamPreviewSession() {
        Log.v("a", "createCamPreviewSession()");

        Surface texSurface1 = new Surface(tv1.getSurfaceTexture());
        Surface texSurface2 = new Surface(tv2.getSurfaceTexture());
        Surface rawSurface = rawImgReader.getSurface();
        try {

            capRequestBuilder = camDev.createCaptureRequest(camDev.TEMPLATE_PREVIEW);
            capRequestBuilder.addTarget(texSurface1);
            capRequestBuilder.addTarget(texSurface2);

            // これをやるとcapture()した後連続で写真が保存されつづける
            // capRequestBuilder.addTarget(rawSurface);

            // preview
            camDev.createCaptureSession(Arrays.asList(texSurface1, texSurface2, rawSurface),
                    new CameraCaptureSession.StateCallback() {
                        // camDev.createCaptureSession(Arrays.asList(texSurface1), new
                        // CameraCaptureSession.StateCallback(){
                        @Override
                        public void onConfigured(@NonNull CameraCaptureSession session) {
                            capSession = session;
                            capRequestBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
                            capRequestBuilder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, 100000000L);
                            capRequestBuilder.set(CaptureRequest.SENSOR_SENSITIVITY, 3200);
                            capRequestBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                            capRequestBuilder.set(CaptureRequest.LENS_FOCUS_DISTANCE, -1.0f);
                            // EIS
                            capRequestBuilder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
                            // OIS
                            capRequestBuilder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
                            // 開き直したときも, 前と同じズームで始める
                            setZoomCrop(zoomMode);

                            // preview
                            try {
                                capSession.setRepeatingRequest(capRequestBuilder.build(), null, backgroundHandler);
                            } catch (CameraAccessException e) {
                                e.printStackTrace();
                            }
                        }

                        @Override
                        public void onConfigureFailed(@NonNull CameraCaptureSession session) {

                        }
                    }, null);
        } catch (CameraAccessException e) {
            e.printStackTrace();
        }
    }

    // カメラが受け付ける範囲に収めた ISO. カメラを開く前はそのまま返す
    public int clampIso(int iso) {
        Range<Integer> r = camCharacteristics != null
                ? camCharacteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) : null;
        return r != null ? r.clamp(iso) : iso;
    }

    // ズームを切り替える (0:noZoom 1:focus 2:pointing).
    // カメラを開く前でも覚えておき, 開いたときに同じズームで始める
    public void setZoom(int zoom) {
        if (capRequestBuilder == null || capSession == null) {
            zoomMode = zoom;
            transformTextures(zoom);
            return;
        }
        changeValueOfPreview(0, -100, 0, zoom);
    }

    // センサーの切り出し. focus のときだけ一次光のあたりを 1/4 に切り出し, ほかは全体を使う
    // (pointing はプレビューの拡大だけで, 切り出しはしない)
    private void setZoomCrop(int zoom) {
        Rect sensorRect = camCharacteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (zoom == 1) {
            int cropW = sensorRect.width() / 4;
            // int cropH = cropW * maxH/maxW;
            int cropH = sensorRect.height() / 4;
            int cropX = (sensorRect.width() - cropW) / 2;
            int cropY = (int) ((float) profile.focusZoomCenterY() * (float) sensorRect.height() - (float) cropH / 2.0F);

            Log.d("a", String.format("%d,%d,%d,%d", cropX, cropY, cropX + cropW, cropY + cropH));

            Rect zoomRect = new Rect(cropX, cropY, cropX + cropW, cropY + cropH);

            // capRequestBuilder.set(CaptureRequest.CONTROL_ZOOM_RATIO, 3.0f);
            // capRequestBuilder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            // CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            capRequestBuilder.set(CaptureRequest.SCALER_CROP_REGION, zoomRect);
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                capRequestBuilder.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1.0f);
            }
            capRequestBuilder.set(CaptureRequest.SCALER_CROP_REGION, sensorRect);
        }
    }

    // iso 50,64,80,100,
    // 125,160,200,250,
    // 320,400,500,640,
    // 800,1600,3200
    public void changeValueOfPreview(int iso, float fd, long expo, int zoom) {
        // カメラを開く前 (プレビューがまだない) は何もしない
        if (capRequestBuilder == null || capSession == null) {
            return;
        }

        if (iso != 0) {
            capRequestBuilder.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
        }
        if (fd != -100) {
            capRequestBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
            capRequestBuilder.set(CaptureRequest.LENS_FOCUS_DISTANCE, fd);
        }
        if (expo != 0) {
            capRequestBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            capRequestBuilder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expo);
        }
        if (zoom != -1) {
            zoomMode = zoom;
            transformTextures(zoom);
            setZoomCrop(zoom);
        }

        // preview (オートフォーカス中はレンズが止まったかを見続ける)
        try {
            capSession.setRepeatingRequest(capRequestBuilder.build(), focusing != null ? focusCallback : null,
                    backgroundHandler);
        } catch (CameraAccessException e) {
            e.printStackTrace();
        }
    }

    // 撮影を開始できたら true. カメラの準備ができていなければ false
    public boolean startCaptureSession(long expo, int iso, float fd, int qty, String name, TextView indicator) {
        if (camDev == null || capSession == null || rawImgReader == null || isCapturing || checkOnly
                || focusing != null)
            return false;

        try {
            capSession.abortCaptures();
        } catch (CameraAccessException e) {
            e.printStackTrace();
        }
        sequenceLength = qty;
        sequenceName = name;
        prepare(maxW, maxH);
        this.expo = (int) (expo / 1000000L);
        this.iso = iso;
        this.fd = fd;
        this.indicator = indicator;
        currentCount = 0;
        consecutiveFailures = 0;
        saturatedFrames = 0;
        Log.d("a", String.format("Capturing…\n%s, %d ms, %d, %f\n%d/%d done", name, expo, iso, fd, currentCount, qty));
        // indicator.setText(String.format("Capturing…\n%s, %d ms, %d, %f\n%d/%d
        // done",name,expo,iso,fd,currentCount,qty));

        try {
            capSequenceBuilder = camDev.createCaptureRequest(camDev.TEMPLATE_STILL_CAPTURE);
            capSequenceBuilder.addTarget(rawImgReader.getSurface());

            capSequenceBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            capSequenceBuilder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expo);
            capSequenceBuilder.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
            capSequenceBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
            capSequenceBuilder.set(CaptureRequest.LENS_FOCUS_DISTANCE, fd);

            // Log.v("a", String.format("start capture %d sec",(int)(expo/1000000L)));
        } catch (CameraAccessException e) {
            e.printStackTrace();
            return false;
        }

        isCapturing = true;
        capture();
        return true;
    }

    // UI に失敗を表示して CAPTURE ボタンを押せる状態に戻す
    private void postError(String message) {
        if (indicator == null) {
            Log.e("a", message);
            activity.runOnUiThread(() -> Toast.makeText(activity, message, Toast.LENGTH_LONG).show());
            return;
        }
        indicator.post(new Runnable() {
            @Override
            public void run() {
                setStatus(StatusType.ERROR, message, captureStatusIcon, indicator);
                enableButton(R.id.cap);
                enableButton(R.id.sat_check);
            }
        });
    }

    private void capture() {
        if (!isCapturing) {
            return;
        }
        if (camDev == null || capSession == null) {
            isCapturing = false;
            postError("カメラが閉じられたため撮影を中断しました");
            return;
        }
        if (sequenceLength <= currentCount) {

            // end of capture sequence
            isCapturing = false;
            soundPool.play(alarmSound, 1.0f, 1.0f, 0, 1, 1);
            // save csv & tiff
            // File file = new File(activity.getExternalFilesDir(null), "metadata.csv");
            ContentResolver resolver = activity.getContentResolver();

            ContentValues valuesCsv = new ContentValues();
            Uri uriCsv = getUri(activity, "Documents/FUKASIS-app/imgs/" + sequenceName + "/", "metadata.csv",
                    "text/csv", resolver, valuesCsv);

            // byte[] tiffBytes = processImg(file.getAbsolutePath());

            // if(tiffBytes == null || tiffBytes.length == 0){
            // Log.e("a", "failed to convert dng to tiff");
            // return ;
            // }
            // save tiff
            ContentValues valuesTiff = new ContentValues();
            ContentValues valuesPng = new ContentValues();
            Uri uriTiff = getUri(activity, "Documents/FUKASIS-app/imgs/" + sequenceName + "/", "stacked.tif",
                    "image/tiff", resolver, valuesTiff);
            Uri uriPng = getUri(activity, "Documents/FUKASIS-app/imgs/" + sequenceName + "/", "stacked.jpg",
                    "image/jpeg", resolver, valuesPng);

            // save tiff
            // ContentValues values = new ContentValues();
            // values.put(MediaStore.MediaColumns.DISPLAY_NAME, "stacked.tif");
            // values.put(MediaStore.MediaColumns.MIME_TYPE, "image/tiff");
            // values.put(MediaStore.MediaColumns.RELATIVE_PATH,
            // "Documents/FUKASIS-app/imgs/" + sequenceName);

            // Uri uri =
            // activity.getContentResolver().insert(MediaStore.Files.getContentUri("external"),
            // values);

            String saveError = null;
            if (uriCsv == null || uriTiff == null || uriPng == null) {
                saveError = "保存先のファイルを作成できません";
            } else {
                // csv(metadata)
                try (OutputStream output = activity.getContentResolver().openOutputStream(uriCsv, "wt")) {

                    // 後ろの cfa はスペクトル出力が別の端末で行われても Bayer 配列を正しく扱うため
                    String metadata = String.format(Locale.US, "%s, %s,  ISO %d, fd %f, %d msec * %d , cfa %s, device %s",
                            sequenceName, Instant.now().toString(), iso, fd, expo, sequenceLength,
                            DeviceProfile.cfaName(cfa), Build.MODEL);

                    output.write(metadata.getBytes("UTF-8"));
                    finishOutput(resolver, uriCsv, valuesCsv, true);

                    Log.d("a", "csv saved at " + uriCsv.toString());
                } catch (IOException e) {
                    e.printStackTrace();
                    finishOutput(resolver, uriCsv, valuesCsv, false);
                    saveError = "metadata.csv の保存に失敗しました";
                }
                // imgs
                String imgError;
                try (ParcelFileDescriptor pfdTiff = resolver.openFileDescriptor(uriTiff, "wt");
                        ParcelFileDescriptor pfdPng = resolver.openFileDescriptor(uriPng, "wt")) {
                    if (pfdTiff != null && pfdPng != null) {
                        imgError = saveImg(pfdTiff.getFd(), pfdPng.getFd(), cfa);
                    } else {
                        imgError = "画像ファイルを開けません";
                    }
                } catch (IOException e) {
                    e.printStackTrace();
                    imgError = "画像の保存に失敗しました: " + e.getMessage();
                }
                boolean imgSaved = imgError.isEmpty();
                finishOutput(resolver, uriTiff, valuesTiff, imgSaved);
                finishOutput(resolver, uriPng, valuesPng, imgSaved);
                if (!imgSaved) {
                    saveError = imgError;
                } else {
                    Log.d("a", "saved");
                }
            }
            if (saveError != null) {
                postError(saveError);
                return;
            }

            /*
             * // save csv
             * ContentValues values = new ContentValues();
             * values.put(MediaStore.MediaColumns.DISPLAY_NAME, "CSV_" +
             * System.currentTimeMillis() + ".csv");
             * values.put(MediaStore.MediaColumns.MIME_TYPE, "text/csv");
             * values.put(MediaStore.MediaColumns.IS_PENDING, 1);
             * values.put(MediaStore.MediaColumns.RELATIVE_PATH,
             * "Documents/FUKASIS-app/imgs/" + sequenceName + "/");
             * 
             * resolver = activity.getContentResolver();
             * Uri uri = resolver.insert(MediaStore.Files.getContentUri("external"),
             * values);
             * // copy to mediastore
             * if(uri != null){
             * try(FileInputStream input = new FileInputStream(file)){
             * OutputStream output = activity.getContentResolver().openOutputStream(uri);
             * 
             * byte[] buff1 = new byte[1024 * 4];
             * int length;
             * while((length = input.read(buff1)) > 0){
             * output.write(buff1, 0, length);
             * }
             * 
             * values.clear();
             * values.put(MediaStore.MediaColumns.IS_PENDING, 0);
             * resolver.update(uri, values, null, null);
             * 
             * Log.d("a", "csv saved at "+uri.toString());
             * //String[] fileNames = getExternalFilesDir(null).list();
             * //for(int i=0; i<fileNames.length; i++){
             * // Log.d("a", fileNames[i]);
             * //}
             * }catch(IOException e){
             * e.printStackTrace();
             * resolver.delete(uri, null, null);
             * }
             * }
             */
            indicator.post(new Runnable() {
                @Override
                public void run() {
                    String message = withSaturationWarning(activity.getString(R.string.status_capture_completed,
                             sequenceName, expo, iso, fd, currentCount, sequenceLength));
                    setStatus(StatusType.SUCCESS, message, captureStatusIcon, indicator);

                    // Context 経由で Activity から CAPTURE ボタンを取得して透明度を戻す
                    if (indicator.getContext() instanceof Activity) {
                        Activity activity = (Activity) indicator.getContext();
                        Button capBtn = activity.findViewById(R.id.cap);

                        if (capBtn != null) {
                            capBtn.setAlpha(1.0f); // ボタンの透明度を元に戻す
                            capBtn.setEnabled(true); // もし無効化（Disabled）していた場合はタップ可能に戻す
                        }
                        enableButton(R.id.sat_check);
                    }
                }
            });
            Log.d("a", "capture sequence done !");
        } else {
            indicator.post(new Runnable() {
                @Override
                public void run() {
                    String message = withSaturationWarning(activity.getString(R.string.status_capturing, sequenceName, expo, iso, fd, currentCount, sequenceLength));
                    setStatus(StatusType.LOADING, message, captureStatusIcon, indicator);

                }
            });
            try {
                capSession.capture(capSequenceBuilder.build(), capCallback, backgroundHandler);
                Log.d("a", "start capture No." + currentCount);
            } catch (CameraAccessException | IllegalStateException e) {
                e.printStackTrace();
                isCapturing = false;
                postError("撮影に失敗しました: " + e.getMessage());
            }
        }
        return;
    }
    
    // 白飛びチェック: 今の設定で 1 枚だけ試し撮りし, 一次光領域の RAW 値を調べる (保存はしない)。
    // 試し撮りを始められたら true
    public boolean startSaturationCheck(long expo, int iso, float fd, TextView indicator) {
        if (camDev == null || capSession == null || rawImgReader == null || isCapturing || checkOnly
                || focusing != null) {
            return false;
        }
        this.indicator = indicator;
        try {
            capSession.abortCaptures();

            CaptureRequest.Builder builder = camDev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            builder.addTarget(rawImgReader.getSurface());
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expo);
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, fd);

            checkOnly = true;
            capSession.capture(builder.build(), checkCallback, backgroundHandler);
            return true;
        } catch (CameraAccessException | IllegalStateException e) {
            e.printStackTrace();
            checkOnly = false;
            return false;
        }
    }

    // 自動露出: startNs から試し撮りを繰り返し, 一次光領域のピークがちょうどよくなる露光時間を
    // minNs - maxNs の中で探す. 試し撮りは保存しない.
    // 始められたら true. 経過と結果は listener に UI スレッドで届く
    public boolean startAutoExposure(long startNs, long minNs, long maxNs, int iso, float fd,
            AutoExposureListener listener) {
        if (camDev == null || capSession == null || rawImgReader == null || isCapturing || checkOnly
                || focusing != null || whiteLevel <= 0) {
            return false;
        }
        try {
            capSession.abortCaptures();
        } catch (CameraAccessException | IllegalStateException e) {
            e.printStackTrace();
            return false;
        }
        metering = new AutoExposure(startNs, minNs, maxNs);
        meteringCancelled = false;
        meteringListener = listener;
        meteringIso = iso;
        meteringFd = fd;
        checkOnly = true;
        if (!shootMetering()) {
            finishMetering(null);
        }
        return true;
    }

    // 自動露出をやめる. 今撮っている 1 枚が終わったら, 露光時間を変えずに終わる
    public void cancelAutoExposure() {
        meteringCancelled = true;
    }

    private boolean shootMetering() {
        AutoExposure m = metering;
        if (m == null || capSession == null) {
            return false;
        }
        final long ns = m.exposureNs();
        try {
            CaptureRequest.Builder builder = camDev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            builder.addTarget(rawImgReader.getSurface());
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns);
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, meteringIso);
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, meteringFd);
            capSession.capture(builder.build(), checkCallback, backgroundHandler);
        } catch (CameraAccessException | IllegalStateException e) {
            e.printStackTrace();
            return false;
        }
        final AutoExposureListener listener = meteringListener;
        if (listener != null) {
            activity.runOnUiThread(() -> listener.onAutoExposureShot(ns));
        }
        return true;
    }

    private void onMeteringImage(SaturationChecker.Result result) {
        AutoExposure m = metering;
        if (m == null) {
            return;
        }
        if (result == null || meteringCancelled) {
            finishMetering(null);
            return;
        }
        if (m.feed(result.anySaturated(), AutoExposure.fill(result, blackLevel))) {
            if (!shootMetering()) {
                finishMetering(null);
            }
            return;
        }
        finishMetering(m);
    }

    // 自動露出の後始末 (m が null なら失敗か中断). プレビューを決まった露光時間で再開し, ボタンを戻す
    private void finishMetering(final AutoExposure m) {
        final AutoExposureListener listener = meteringListener;
        metering = null;
        meteringListener = null;
        checkOnly = false;
        try {
            if (capSession != null) {
                if (m != null) {
                    capRequestBuilder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, m.exposureNs());
                }
                capSession.setRepeatingRequest(capRequestBuilder.build(), null, backgroundHandler);
            }
        } catch (CameraAccessException | IllegalStateException e) {
            e.printStackTrace();
        }
        activity.runOnUiThread(() -> {
            if (listener != null) {
                if (m != null) {
                    listener.onAutoExposureFinished(m.outcome(), m.exposureNs(), m.fill());
                } else {
                    listener.onAutoExposureFinished(null, 0, 0);
                }
            }
            enableButton(R.id.cap);
            enableButton(R.id.sat_check);
        });
    }

    // オートフォーカス: fd バーの目盛り min - max (1 目盛り = fd 0.01) を粗→細でスイープする.
    // 撮影・試し撮り・自動露出の最中は始めない. 始められたら true
    public boolean startAutoFocus(int min, int max, AutoFocusListener listener) {
        if (camDev == null || capSession == null || capRequestBuilder == null || isCapturing || checkOnly
                || metering != null || focusing != null || backgroundHandler == null) {
            return false;
        }
        final AutoFocus af = new AutoFocus(min, max);
        focusStartFd = capRequestBuilder.get(CaptureRequest.LENS_FOCUS_DISTANCE);
        focusCancelled = false;
        focusListener = listener;
        focusing = af;
        backgroundHandler.post(() -> moveFocus(af));
        return true;
    }

    // オートフォーカスをやめる. fd は始める前の値に戻る
    public void cancelAutoFocus() {
        focusCancelled = true;
        final AutoFocus af = focusing;
        final Handler handler = backgroundHandler;
        if (af != null && handler != null) {
            handler.post(() -> {
                if (focusing == af && !focusGrabbing) {
                    finishFocus(af);
                }
            });
        }
    }

    public boolean isAutoFocusing() {
        return focusing != null;
    }

    // af.current() の位置にレンズを動かし, 止まるのを待つ (backgroundHandler の上で呼ぶ)
    private void moveFocus(final AutoFocus af) {
        if (focusing != af) {
            return;
        }
        if (focusCancelled || capSession == null) {
            finishFocus(af);
            return;
        }
        final int position = af.current();
        final int tag = ++focusTag;
        focusStableFrames = 0;
        focusGrabbing = false;
        try {
            capRequestBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
            capRequestBuilder.set(CaptureRequest.LENS_FOCUS_DISTANCE, position / 100.0f);
            capRequestBuilder.setTag(tag);
            capSession.setRepeatingRequest(capRequestBuilder.build(), focusCallback, backgroundHandler);
        } catch (CameraAccessException | IllegalStateException e) {
            e.printStackTrace();
            finishFocus(af);
            return;
        }
        final AutoFocusListener listener = focusListener;
        final int done = af.measured() + 1;
        final int total = af.total();
        if (listener != null) {
            activity.runOnUiThread(() -> listener.onAutoFocusStep(position, done, total));
        }
        // フレームが届かない (露光がとても長いなど) ときの逃げ道
        Long expoNs = capRequestBuilder.get(CaptureRequest.SENSOR_EXPOSURE_TIME);
        long timeoutMs = FOCUS_STEP_TIMEOUT_MS + (expoNs != null ? 3 * expoNs / 1000000L : 0);
        backgroundHandler.postDelayed(() -> {
            if (focusing == af && focusTag == tag && !focusGrabbing) {
                grabFocusFrame(af, tag);
            }
        }, timeoutMs);
    }

    private final CameraCaptureSession.CaptureCallback focusCallback = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(@NonNull CameraCaptureSession session, @NonNull CaptureRequest request,
                @NonNull TotalCaptureResult result) {
            final AutoFocus af = focusing;
            Object tag = request.getTag();
            if (af == null || focusGrabbing || !(tag instanceof Integer) || (Integer) tag != focusTag) {
                return;
            }
            Integer lensState = result.get(CaptureResult.LENS_STATE);
            if (lensState != null && lensState != CaptureResult.LENS_STATE_STATIONARY) {
                focusStableFrames = 0;
                return;
            }
            focusStableFrames++;
            if (focusStableFrames >= FOCUS_STABLE_FRAMES) {
                grabFocusFrame(af, focusTag);
            }
        }
    };

    // 今のプレビュー (tv1) を取り込んで評価値を計算し, 次の位置へ進む
    private void grabFocusFrame(final AutoFocus af, final int tag) {
        focusGrabbing = true;
        activity.runOnUiThread(() -> {
            Bitmap bmp = (focusing == af && tv1 != null && tv1.isAvailable()) ? tv1.getBitmap() : null;
            final int w = bmp != null ? bmp.getWidth() : 0;
            final int h = bmp != null ? bmp.getHeight() : 0;
            final int[] pixels = bmp != null ? new int[w * h] : null;
            if (bmp != null) {
                bmp.getPixels(pixels, 0, w, 0, 0, w, h);
                bmp.recycle();
            }
            Handler handler = backgroundHandler;
            if (handler == null) {
                return;
            }
            handler.post(() -> {
                if (focusing != af || focusTag != tag) {
                    return;
                }
                if (focusCancelled) {
                    finishFocus(af);
                    return;
                }
                double score = pixels != null ? AutoFocus.sharpness(pixels, w, h) : Double.NaN;
                Log.d("a", String.format(Locale.US, "autofocus fd=%.2f score=%.6f", af.current() / 100.0f, score));
                if (af.feed(score)) {
                    moveFocus(af);
                } else {
                    finishFocus(af);
                }
            });
        });
    }

    // オートフォーカスの後始末. 答えが出たらその fd, 出なければ始める前の fd でプレビューを続ける
    private void finishFocus(final AutoFocus af) {
        final AutoFocusListener listener = focusListener;
        final Integer best = (!focusCancelled && af.isDone()) ? af.best() : null;
        focusing = null;
        focusListener = null;
        focusGrabbing = false;
        focusTag++;
        try {
            if (capSession != null && capRequestBuilder != null) {
                capRequestBuilder.setTag(null);
                if (best != null) {
                    capRequestBuilder.set(CaptureRequest.LENS_FOCUS_DISTANCE, best / 100.0f);
                } else if (focusStartFd != null) {
                    capRequestBuilder.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusStartFd);
                }
                capSession.setRepeatingRequest(capRequestBuilder.build(), null, backgroundHandler);
            }
        } catch (CameraAccessException | IllegalStateException e) {
            e.printStackTrace();
        }
        activity.runOnUiThread(() -> {
            if (listener != null) {
                listener.onAutoFocusFinished(best);
            }
        });
    }

    // 試し撮りの後始末。止まっているプレビューを再開し, 結果を表示してボタンを戻す
    private void finishSaturationCheck(final SaturationChecker.Result result) {
        checkOnly = false;
        try {
            if (capSession != null) {
                capSession.setRepeatingRequest(capRequestBuilder.build(), null, backgroundHandler);
            }
        } catch (CameraAccessException | IllegalStateException e) {
            e.printStackTrace();
        }
        indicator.post(new Runnable() {
            @Override
            public void run() {
                if (result == null) {
                    setStatus(StatusType.ERROR, activity.getString(R.string.error_saturation_check_failed),
                            captureStatusIcon, indicator);
                } else {
                    setStatus(result.anySaturated() ? StatusType.ERROR : StatusType.SUCCESS,
                            saturationMessage(result), captureStatusIcon, indicator);
                }
                enableButton(R.id.cap);
                enableButton(R.id.sat_check);
            }
        });
    }

    private final CameraCaptureSession.CaptureCallback checkCallback = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureFailed(@NonNull CameraCaptureSession session, @NonNull CaptureRequest request,
                @NonNull CaptureFailure failure) {
            if (checkOnly) {
                if (metering != null) {
                    finishMetering(null);
                } else {
                    finishSaturationCheck(null);
                }
            }
        }
    };

    // 一次光領域の白飛びを調べる。調べられなければ null
    private SaturationChecker.Result analyzeSaturation(Image img) {
        if (img == null || whiteLevel <= 0) {
            return null;
        }
        try {
            Image.Plane plane = img.getPlanes()[0];
            return SaturationChecker.analyze(plane.getBuffer(), plane.getRowStride(), img.getWidth(),
                    img.getHeight(), whiteLevel, cfa);
        } catch (RuntimeException e) {
            // チェックの失敗で撮影そのものを止めない
            e.printStackTrace();
            return null;
        }
    }

    private String saturationMessage(SaturationChecker.Result result) {
        String message = activity.getString(R.string.saturation_peaks,
                result.peakPercent(SaturationChecker.R),
                result.peakPercent(SaturationChecker.G),
                result.peakPercent(SaturationChecker.B));
        if (!result.anySaturated()) {
            return message + "\n" + activity.getString(R.string.saturation_ok);
        }
        String[] names = { "R", "G", "B" };
        StringBuilder channels = new StringBuilder();
        for (int ch = 0; ch < names.length; ch++) {
            if (result.isSaturated(ch)) {
                if (channels.length() > 0) {
                    channels.append(", ");
                }
                channels.append(names[ch]);
            }
        }
        return message + "\n" + activity.getString(R.string.saturation_warning, channels.toString());
    }

    // capture sequence 中に白飛びしたフレームがあれば, その枚数を status に書き足す
    private String withSaturationWarning(String message) {
        if (saturatedFrames > 0) {
            message += "\n" + activity.getString(R.string.saturation_frames_warning, saturatedFrames, currentCount);
        }
        return message;
    }

    private void enableButton(int id) {
        Button button = activity.findViewById(id);
        if (button != null) {
            button.setAlpha(1.0f);
            button.setEnabled(true);
        }
    }

    // ステータス用の enum
    public enum StatusType {
        SUCCESS,
        ERROR,
        LOADING
    }

    // $使用例： setStatus(StatusType.LOADING, message, captureStatusIcon, indicator);
    public static void setStatus(StatusType type, String message, ImageView captureStatusIcon,
            TextView messageIndicator) {
        // 1. テキストの更新
        if (messageIndicator != null) {
            messageIndicator.setText(message);
        }

        // 2. ガード節
        if (captureStatusIcon == null || type == null) {
            return;
        }

        // 3. タイプに応じた処理切り替え
        switch (type) {
            case SUCCESS:
                captureStatusIcon.setImageResource(R.drawable.ic_check);
                break;

            case ERROR:
                captureStatusIcon.setImageResource(R.drawable.ic_cross);
                break;

            case LOADING:
                CircularProgressDrawable progressDrawable = new CircularProgressDrawable(
                        captureStatusIcon.getContext());
                progressDrawable.setStyle(CircularProgressDrawable.DEFAULT);
                progressDrawable.setColorSchemeColors(Color.parseColor("#bbb7bd"));
                progressDrawable.start();

                captureStatusIcon.setImageDrawable(progressDrawable);
                break;
        }
    }

    // RAW 画像とそのキャプチャ結果(メタデータ)は別々のコールバックで, 順不同に届く.
    // SENSOR_TIMESTAMP が一致する組がそろってから処理する (どちらも backgroundHandler 上で呼ばれる)
    private Image pendingImage;
    private TotalCaptureResult pendingResult;
    private static final int MAX_CONSECUTIVE_FAILURES = 3;
    private int consecutiveFailures = 0;

    private final CameraCaptureSession.CaptureCallback capCallback = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(@NonNull CameraCaptureSession session, @NonNull CaptureRequest request,
                @NonNull TotalCaptureResult result) {
            super.onCaptureCompleted(session, request, result);
            synchronized (Cam.this) {
                pendingResult = result;
            }
            processCapturedFrame();
        }

        @Override
        public void onCaptureFailed(@NonNull CameraCaptureSession session, @NonNull CaptureRequest request,
                @NonNull CaptureFailure failure) {
            super.onCaptureFailed(session, request, failure);
            Log.d("a", "capture failed: " + failure.getReason());
            synchronized (Cam.this) {
                if (pendingImage != null) {
                    pendingImage.close();
                    pendingImage = null;
                }
                pendingResult = null;
            }
            // 同じ番号をもう一度撮る
            if (backgroundHandler != null) {
                backgroundHandler.postDelayed(() -> capture(), 1000);
            }
        }
    };
    private final ImageReader.OnImageAvailableListener onRawImageAvailableListener = new ImageReader.OnImageAvailableListener() {
        @Override
        public void onImageAvailable(ImageReader reader) { // ?キャプチャ？
            Log.v("a", "img available");
            if (burstActive) {
                // 連射中は専用処理へ (1 枚ずつ保存する)
                onBurstImageAvailable(reader);
                return;
            }
            Image img = reader.acquireNextImage();
            if (checkOnly) {
                // 白飛びチェック用の試し撮り (保存もスタックもしない)
                SaturationChecker.Result result = analyzeSaturation(img);
                if (img != null) {
                    img.close();
                }
                if (metering != null) {
                    // 自動露出の試し撮り
                    onMeteringImage(result);
                } else {
                    finishSaturationCheck(result);
                }
                return;
            }
            if (img == null) {
                return;
            }
            if (!isCapturing) {
                img.close();
                return;
            }
            synchronized (Cam.this) {
                if (pendingImage != null) {
                    pendingImage.close();
                }
                pendingImage = img;
            }
            processCapturedFrame();
        }
    };

    private void processCapturedFrame() {
        Image img;
        TotalCaptureResult result;
        synchronized (this) {
            if (pendingImage == null || pendingResult == null) {
                return;
            }
            Long resultTimestamp = pendingResult.get(CaptureResult.SENSOR_TIMESTAMP);
            if (resultTimestamp != null && resultTimestamp != pendingImage.getTimestamp()) {
                // 組にならないので古い方を捨てて, 新しい方の相方を待つ
                if (resultTimestamp < pendingImage.getTimestamp()) {
                    pendingResult = null;
                } else {
                    pendingImage.close();
                    pendingImage = null;
                }
                return;
            }
            img = pendingImage;
            result = pendingResult;
            pendingImage = null;
            pendingResult = null;
        }

        String accumulateError;
        boolean saturated = false;
        try {
            Log.d("a", "end capture No." + currentCount);
            // left vol. right vol. priority loop speed
            soundPool.play(shatterSound, 1.0f, 1.0f, 0, 0, 1);

            saveDNG(img, result);
            SaturationChecker.Result saturation = analyzeSaturation(img);
            saturated = saturation != null && saturation.anySaturated();
            Image.Plane plane = img.getPlanes()[0];
            ByteBuffer buff = plane.getBuffer();

            // accumulate with OpenCVc++
            accumulateError = accumulateImg(buff, plane.getRowStride(), buff.remaining());
        } catch (RuntimeException e) {
            e.printStackTrace();
            accumulateError = String.valueOf(e.getMessage());
        } finally {
            img.close();
        }

        if (!accumulateError.isEmpty()) {
            // 積算できなかったフレームは枚数に数えず撮り直す. 続けて失敗するなら諦める
            Log.e("a", "accumulate failed: " + accumulateError);
            consecutiveFailures++;
            if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                isCapturing = false;
                postError("画像の積算に失敗しました: " + accumulateError);
                return;
            }
        } else {
            consecutiveFailures = 0;
            currentCount++;
            if (saturated) {
                saturatedFrames++;
            }
        }

        indicator.post(new Runnable() {
            @Override
            public void run() {
                String message = withSaturationWarning(activity.getString(R.string.status_capturing, sequenceName,
                        expo, iso, fd, currentCount, sequenceLength));
                setStatus(StatusType.LOADING, message, captureStatusIcon, indicator);
            }
        });

        if (backgroundHandler != null) {
            backgroundHandler.postDelayed(() -> capture(), 1000);
        }
    }

    // ===================== 連射撮影 (黒点推定用) =====================
    // シーケンス撮影 (重ねて 1 枚にする) とは別のモード。1 枚ずつ imgs/<name>_001/ ... に保存し、
    // 露出・ISO・fd は開始時の値で全フレーム固定する。決まりごとは BurstPlan を参照。

    public interface BurstListener {
        void onBurstFinished();
    }

    private final Object burstLock = new Object();
    private volatile boolean burstActive = false;
    private boolean burstStopRequested = false;
    private boolean burstInFlight = false;
    private String burstBase;
    private int burstTarget;
    private long burstIntervalNs;
    private boolean burstSaveDng;
    private long burstExpoNs;
    private int burstIso;
    private float burstFd;
    private Instant burstT0Wall;
    private long burstT0Ns;
    private boolean burstRealtimeClock;
    private long burstLastRequestNs;
    private int burstCount; // 保存できた枚数
    private int burstFailures; // 続けて失敗した回数
    private long burstPrevStartNs;
    private double burstLastDtS;
    private long burstFirstExpo;
    private int burstFirstIso;
    private float burstFirstFd;
    private boolean burstConditionsChanged;
    private Image burstPendingImage;
    private TotalCaptureResult burstPendingResult;
    private OutputStream burstLog;
    private CaptureRequest burstRequest;
    private TextView burstIndicator;
    private BurstListener burstListener;
    private final Runnable burstNext = this::burstCaptureNext;

    public boolean isBurstActive() {
        return burstActive;
    }

    /**
     * 連射を始める。t0Wall / t0ElapsedNs / t0MonoNs は開始ボタンを押した瞬間に取った時刻 (t=0)。
     * 始められなければ理由を、始めたら null を返す。
     */
    public String startBurst(String base, double intervalS, int frames, long expoNs, int iso, float fd, int zoom,
            boolean saveDng, Instant t0Wall, long t0ElapsedNs, long t0MonoNs, TextView indicator,
            BurstListener listener) {
        String err = BurstPlan.validate(base, intervalS, frames, expoNs);
        if (err != null)
            return err;
        if (camDev == null || capSession == null || backgroundHandler == null || rawImgReader == null)
            return "Camera is not ready.";
        synchronized (burstLock) {
            if (burstActive)
                return "Burst is already running.";

            ContentResolver resolver = activity.getContentResolver();
            if (fileExists(resolver, BurstPlan.LOG_DIR, base + ".csv")
                    || fileExists(resolver, BurstPlan.frameDir(base, 1), "metadata.csv")) {
                return "The name \"" + base + "\" is already used. Please choose another name.";
            }

            // センサーのタイムスタンプと同じ時計を t=0 の基準にする
            Integer src = camCharacteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
            burstRealtimeClock = src != null && src == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;
            burstT0Ns = burstRealtimeClock ? t0ElapsedNs : t0MonoNs;
            burstT0Wall = t0Wall;

            try {
                // 全条件固定: 3A は使わず、開始時の値を 1 つのリクエストに焼き込んで全フレームで使い回す
                CaptureRequest.Builder b = camDev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                b.addTarget(rawImgReader.getSurface());
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expoNs);
                b.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, fd);
                b.set(CaptureRequest.CONTROL_AWB_LOCK, true);
                b.set(CaptureRequest.BLACK_LEVEL_LOCK, true);
                b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
                b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
                burstRequest = b.build();
            } catch (CameraAccessException | IllegalStateException e) {
                e.printStackTrace();
                return "Could not prepare the burst: " + e.getMessage();
            }

            try {
                ContentValues values = new ContentValues();
                Uri uri = getUri(activity, BurstPlan.LOG_DIR, base + ".csv", "text/csv", resolver, values);
                if (uri == null)
                    return "Could not create the burst log.";
                burstLog = resolver.openOutputStream(uri, "wt");
                String source = burstRealtimeClock ? "REALTIME" : "UNKNOWN(monotonic)";
                burstLog.write(BurstPlan.logPreamble(base, t0Wall, intervalS, frames, iso, fd, expoNs, zoom, source)
                        .getBytes("UTF-8"));
                burstLog.flush();
            } catch (IOException e) {
                e.printStackTrace();
                closeBurstLog();
                return "Could not create the burst log: " + e.getMessage();
            }

            burstBase = base;
            burstTarget = frames;
            burstIntervalNs = (long) Math.round(intervalS * 1e9);
            burstSaveDng = saveDng;
            burstExpoNs = expoNs;
            burstIso = iso;
            burstFd = fd;
            burstCount = 0;
            burstFailures = 0;
            burstPrevStartNs = -1;
            burstLastDtS = Double.NaN;
            burstConditionsChanged = false;
            burstStopRequested = false;
            burstInFlight = false;
            burstPendingImage = null;
            burstPendingResult = null;
            burstIndicator = indicator;
            burstListener = listener;
            burstActive = true;
            Log.d("a", String.format(Locale.ROOT, "burst start %s, interval %.2f s, %d frames, %d ns, ISO %d, fd %f",
                    base, intervalS, frames, expoNs, iso, fd));
        }
        backgroundHandler.post(burstNext);
        return null;
    }

    /** 手動停止。撮影中の 1 枚は保存してから止める */
    public void stopBurst() {
        Handler h = backgroundHandler;
        if (h == null)
            return;
        h.post(() -> {
            synchronized (burstLock) {
                if (!burstActive)
                    return;
                burstStopRequested = true;
                if (!burstInFlight) {
                    h.removeCallbacks(burstNext);
                    finishBurstLocked("stopped by user", false);
                }
            }
        });
    }

    private void abortBurst(String reason) {
        synchronized (burstLock) {
            if (!burstActive)
                return;
            if (backgroundHandler != null)
                backgroundHandler.removeCallbacks(burstNext);
            finishBurstLocked(reason, true);
        }
    }

    private long burstNowNs() {
        return burstRealtimeClock ? SystemClock.elapsedRealtimeNanos() : System.nanoTime();
    }

    private void burstCaptureNext() {
        synchronized (burstLock) {
            if (!burstActive)
                return;
            if (burstStopRequested) {
                finishBurstLocked("stopped by user", false);
                return;
            }
            if (burstCount >= burstTarget) {
                finishBurstLocked("completed", false);
                return;
            }
            if (capSession == null) {
                finishBurstLocked("camera closed", true);
                return;
            }
            burstLastRequestNs = burstNowNs();
            try {
                capSession.capture(burstRequest, burstCallback, backgroundHandler);
                burstInFlight = true;
            } catch (CameraAccessException | IllegalStateException e) {
                e.printStackTrace();
                finishBurstLocked("capture error: " + e.getMessage(), true);
                return;
            }
            postBurstStatus(StatusType.LOADING, "Burst capturing…");
        }
    }

    private final CameraCaptureSession.CaptureCallback burstCallback = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(@NonNull CameraCaptureSession session, @NonNull CaptureRequest request,
                @NonNull TotalCaptureResult result) {
            synchronized (burstLock) {
                if (!burstActive)
                    return;
                burstPendingResult = result;
                tryProcessBurstLocked();
            }
        }

        @Override
        public void onCaptureFailed(@NonNull CameraCaptureSession session, @NonNull CaptureRequest request,
                @NonNull CaptureFailure failure) {
            synchronized (burstLock) {
                if (!burstActive)
                    return;
                burstInFlight = false;
                burstFailures++;
                writeBurstLog("# capture failed (reason " + failure.getReason() + "), retrying\n");
                if (burstFailures >= 5) {
                    finishBurstLocked("too many capture failures", true);
                } else {
                    scheduleNextBurstLocked();
                }
            }
        }
    };

    private void onBurstImageAvailable(ImageReader reader) {
        Image img = reader.acquireNextImage();
        if (img == null)
            return;
        synchronized (burstLock) {
            if (!burstActive) {
                img.close();
                return;
            }
            if (burstPendingImage != null)
                burstPendingImage.close();
            burstPendingImage = img;
            tryProcessBurstLocked();
        }
    }

    // 画像と撮影結果の両方がそろったら保存する (届く順番は端末によって違う)
    private void tryProcessBurstLocked() {
        if (burstPendingImage == null || burstPendingResult == null)
            return;
        Image img = burstPendingImage;
        TotalCaptureResult result = burstPendingResult;
        burstPendingImage = null;
        burstPendingResult = null;

        Long ts = result.get(CaptureResult.SENSOR_TIMESTAMP);
        if (ts != null && ts != img.getTimestamp()) {
            Log.w("a", "burst: image/result timestamp mismatch " + img.getTimestamp() + " / " + ts);
            writeBurstLog("# image/result mismatch, frame skipped\n");
        } else {
            try {
                saveBurstFrameLocked(img, result);
            } catch (Exception e) {
                e.printStackTrace();
                writeBurstLog("# frame " + (burstCount + 1) + " could not be saved: " + e + "\n");
            }
        }
        img.close();
        burstInFlight = false;

        if (burstStopRequested) {
            finishBurstLocked("stopped by user", false);
        } else if (burstCount >= burstTarget) {
            finishBurstLocked("completed", false);
        } else {
            scheduleNextBurstLocked();
        }
    }

    // 前回の撮影を出した時刻 + 間隔を目標に次を出す。間に合っていなければすぐ出す
    private void scheduleNextBurstLocked() {
        if (backgroundHandler == null)
            return;
        long delayMs = BurstPlan.nextDelayMs(burstLastRequestNs, burstNowNs(), burstIntervalNs);
        backgroundHandler.postDelayed(burstNext, delayMs);
    }

    private void saveBurstFrameLocked(Image img, TotalCaptureResult result) throws IOException {
        int index = burstCount + 1;
        String name = BurstPlan.frameName(burstBase, index);
        String dir = BurstPlan.frameDir(burstBase, index);
        long ts = img.getTimestamp(); // 露光開始

        // 端末が実際に使った値 (固定できているかの確認用)
        Long e = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer s = result.get(CaptureResult.SENSOR_SENSITIVITY);
        Float f = result.get(CaptureResult.LENS_FOCUS_DISTANCE);
        long expoA = e != null ? e : burstExpoNs;
        int isoA = s != null ? s : burstIso;
        float fdA = f != null ? f : burstFd;
        if (index == 1) {
            burstFirstExpo = expoA;
            burstFirstIso = isoA;
            burstFirstFd = fdA;
        }
        boolean same = BurstPlan.sameConditions(burstFirstExpo, burstFirstIso, burstFirstFd, expoA, isoA, fdA);
        if (!same)
            burstConditionsChanged = true;

        Instant start = BurstPlan.wallTime(burstT0Wall, burstT0Ns, ts);
        double tStart = BurstPlan.secondsSinceStart(burstT0Ns, ts);
        double dtPrev = burstPrevStartNs < 0 ? Double.NaN : (ts - burstPrevStartNs) / 1e9;

        soundPool.play(shatterSound, 1.0f, 1.0f, 0, 0, 1);
        ContentResolver resolver = activity.getContentResolver();

        // 1 枚だけの「スタック」= その 1 枚そのもの。既存の 1 枚シーケンスと同じ stacked.tif / stacked.jpg になる
        prepare(maxW, maxH);
        Image.Plane plane = img.getPlanes()[0];
        ByteBuffer buff = plane.getBuffer();
        Log.d("a", accumulateImg(buff, plane.getRowStride(), buff.remaining()));

        if (burstSaveDng)
            saveDngAt(img, result, dir, "0.dng");

        ContentValues valuesTiff = new ContentValues();
        ContentValues valuesJpg = new ContentValues();
        Uri uriTiff = getUri(activity, dir, "stacked.tif", "image/tiff", resolver, valuesTiff);
        Uri uriJpg = getUri(activity, dir, "stacked.jpg", "image/jpeg", resolver, valuesJpg);
        if (uriTiff == null || uriJpg == null)
            throw new IOException("could not create stacked.tif / stacked.jpg");
        try (ParcelFileDescriptor pfdTiff = resolver.openFileDescriptor(uriTiff, "wt");
                ParcelFileDescriptor pfdJpg = resolver.openFileDescriptor(uriJpg, "wt")) {
            if (pfdTiff == null || pfdJpg == null)
                throw new IOException("could not open stacked.tif / stacked.jpg");
            String imgError = saveImg(pfdTiff.getFd(), pfdJpg.getFd(), cfa);
            if (!imgError.isEmpty())
                throw new IOException(imgError);
        }

        // metadata.csv の 1 行目 (CSV 化で 1 行目にそのまま写される)
        ContentValues valuesCsv = new ContentValues();
        Uri uriCsv = getUri(activity, dir, "metadata.csv", "text/csv", resolver, valuesCsv);
        if (uriCsv == null)
            throw new IOException("could not create metadata.csv");
        try (OutputStream output = resolver.openOutputStream(uriCsv, "wt")) {
            output.write(BurstPlan.metadataLine(name, start, burstIso, burstFd, burstExpoNs,
                    DeviceProfile.cfaName(cfa), Build.MODEL).getBytes("UTF-8"));
        }

        writeBurstLog(BurstPlan.logRow(index, name, start, tStart, dtPrev, expoA, isoA, fdA, same, ts));
        burstPrevStartNs = ts;
        burstLastDtS = dtPrev;
        burstCount = index;
        Log.d("a", "burst saved " + name + " t=" + tStart);
        postBurstStatus(same ? StatusType.LOADING : StatusType.ERROR,
                same ? "Burst capturing…" : "Burst capturing… WARNING: conditions changed!");
    }

    private void saveDngAt(Image img, TotalCaptureResult result, String dir, String fileName) throws IOException {
        ContentResolver resolver = activity.getContentResolver();
        ContentValues values = new ContentValues();
        Uri uri = getUri(activity, dir, fileName, "image/x-adobe-dng", resolver, values);
        if (uri == null)
            throw new IOException("could not create " + fileName);
        DngCreator dngCreator = new DngCreator(camCharacteristics, result);
        try (OutputStream output = resolver.openOutputStream(uri, "wt")) {
            dngCreator.writeImage(output, img);
        } finally {
            dngCreator.close();
        }
    }

    private void finishBurstLocked(String reason, boolean isError) {
        if (!burstActive)
            return;
        burstActive = false;
        burstInFlight = false;
        if (burstPendingImage != null) {
            burstPendingImage.close();
            burstPendingImage = null;
        }
        burstPendingResult = null;
        writeBurstLog(String.format(Locale.ROOT, "# end: %s, %d of %d frames saved\n", reason, burstCount,
                burstTarget));
        if (burstConditionsChanged)
            writeBurstLog("# WARNING: exposure/ISO/fd reported by the camera changed during the burst (see same_as_first)\n");
        closeBurstLog();
        soundPool.play(alarmSound, 1.0f, 1.0f, 0, 1, 1);

        boolean warn = isError || burstConditionsChanged;
        String head = burstConditionsChanged ? "Burst finished (WARNING: conditions changed!)"
                : "Burst finished: " + reason;
        postBurstStatus(warn ? StatusType.ERROR : StatusType.SUCCESS, head);
        Log.d("a", "burst end: " + reason + " " + burstCount + "/" + burstTarget);

        final BurstListener listener = burstListener;
        final TextView ind = burstIndicator;
        if (listener != null && ind != null) {
            ind.post(listener::onBurstFinished);
        }
    }

    private void postBurstStatus(StatusType type, String head) {
        final TextView ind = burstIndicator;
        if (ind == null)
            return;
        double tLast = burstPrevStartNs < 0 ? 0 : BurstPlan.secondsSinceStart(burstT0Ns, burstPrevStartNs);
        String dt = Double.isNaN(burstLastDtS) ? "-" : String.format(Locale.ROOT, "%.2f", burstLastDtS);
        final String message = String.format(Locale.ROOT,
                "%s\nBurst: %s_###, %d/%d saved, t=%.1f s\nInterval: %s s (target %.1f s)\nExposure: %s ms, ISO: %d, Focus: %f",
                head, burstBase, burstCount, burstTarget, tLast, dt, burstIntervalNs / 1e9,
                BurstPlan.exposureMs(burstExpoNs), burstIso, burstFd);
        ind.post(() -> setStatus(type, message, captureStatusIcon, ind));
    }

    private void writeBurstLog(String text) {
        if (burstLog == null)
            return;
        try {
            burstLog.write(text.getBytes("UTF-8"));
            burstLog.flush();
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    private void closeBurstLog() {
        if (burstLog == null)
            return;
        try {
            burstLog.close();
        } catch (IOException e) {
            e.printStackTrace();
        }
        burstLog = null;
    }

    private static boolean fileExists(ContentResolver resolver, String path, String name) {
        String selection = MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH
                + "=?";
        try (Cursor cursor = resolver.query(MediaStore.Files.getContentUri("external"),
                new String[] { MediaStore.MediaColumns._ID }, selection, new String[] { name, path }, null)) {
            return cursor != null && cursor.moveToFirst();
        }
    }


    private void saveDNG(Image img, TotalCaptureResult result) {
        ContentValues values = new ContentValues();
        ContentResolver resolver = activity.getContentResolver();
        Uri uri = getUri(activity, "Documents/FUKASIS-app/imgs/" + sequenceName + "/", currentCount + ".dng",
                "image/x-adobe-dng", resolver, values);
        DngCreator dngCreator = new DngCreator(camCharacteristics, result);
        // ContentResolver resolver = activity.getContentResolver();
        // Uri collection = MediaStore.Files.getContentUri("external");

        // Uri uri = null;
        // String selection = MediaStore.MediaColumns.DISPLAY_NAME + "=?";
        // String[] selectionArgs = new String[]{ currentCount + ".dng" };

        //// search whether same file exists.
        // try(Cursor c = resolver.query(collection,new
        //// String[]{MediaStore.MediaColumns._ID},selection,selectionArgs,null)){
        // if(c != null && c.moveToFirst()){
        // long id = c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID));
        // // exists
        // uri = ContentUris.withAppendedId(collection, id);
        // }
        // }
        //

        // if(uri == null){
        // // does not exist
        // ContentValues values = new ContentValues();
        // values.put(MediaStore.MediaColumns.DISPLAY_NAME, currentCount + ".dng");
        // values.put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng");
        // values.put(MediaStore.MediaColumns.RELATIVE_PATH,
        // "Documents/FUKASIS-app/imgs/" + sequenceName);
        // uri =
        // activity.getContentResolver().insert(MediaStore.Files.getContentUri("external"),
        // values);
        // }

        try {
            if (uri != null) {
                try (OutputStream output = activity.getContentResolver().openOutputStream(uri, "wt")) {
                    dngCreator.writeImage(output, img);
                    Log.d(TAG, "DNG saved at " + uri.toString());

                    values.clear();
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    /*
                     * String[] fileNames = getExternalFilesDir(null).list();
                     * for(int i=0; i<fileNames.length; i++){
                     * Log.d("a", fileNames[i]);
                     * }
                     */
                }
            } else {
                Log.d("a", "uri is null!!!!!!!");
            }
        } catch (IOException e) {
            e.printStackTrace();
        } finally {
            dngCreator.close();
        }

        /*
         * File file = new File(getExternalFilesDir(null), "IMG_" +
         * System.currentTimeMillis() + ".dng");
         * // ()のなかのfileoutputstreamは自動で閉じられる
         * try(FileOutputStream output = new FileOutputStream(file)){
         * dngCreator.writeImage(output, img);
         * Log.d(TAG, "DNG saved at " + file.getAbsolutePath());
         * 
         * String[] fileNames = getExternalFilesDir(null).list();
         * for(int i=0; i<fileNames.length; i++){
         * Log.d("a", fileNames[i]);
         * }
         * }catch(IOException e){
         * e.printStackTrace();
         * }finally{
         * dngCreator.close();
         * }
         */
    }

    public void setTextureListener(TextureView tv) {
        tv.setSurfaceTextureListener(textureListener);
    }

    private final CameraDevice.StateCallback stateCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(@NonNull CameraDevice cam) {
            isOpening = false;
            camDev = cam;
            if (doPreview) {
                createCamPreviewSession();

            }
        }

        @Override
        public void onDisconnected(@NonNull CameraDevice cam) {
            isOpening = false;
            cam.close();
            if (camDev == cam) {
                camDev = null;
                capSession = null;
            }
        }

        @Override
        public void onError(@NonNull CameraDevice cam, int error) {
            isOpening = false;
            cam.close();
            if (camDev == cam) {
                camDev = null;
                capSession = null;
            }
            postError("カメラでエラーが発生しました (" + error + ")");
        }
    };
    private final TextureView.SurfaceTextureListener textureListener = new TextureView.SurfaceTextureListener() {
        @Override
        public void onSurfaceTextureAvailable(@NonNull android.graphics.SurfaceTexture surface, int width, int height) {

            if (tv1.isAvailable() && tv2.isAvailable()) {
                setup();

                // max resolution
                surface.setDefaultBufferSize(maxW, maxH);
                Log.d("a", String.format("%d,%d", maxW, maxH));
                transformTextures(zoomMode);
            }
        }

        @Override
        public void onSurfaceTextureSizeChanged(@NonNull android.graphics.SurfaceTexture surface, int width,
                int height) {
        }

        @Override
        public boolean onSurfaceTextureDestroyed(@NonNull android.graphics.SurfaceTexture surface) {
            return false;
        }

        @Override
        public void onSurfaceTextureUpdated(@NonNull android.graphics.SurfaceTexture surface) {

        }
    };

    public void startBackgroundThread() {
        if (backgroundThread != null) {
            return;
        }
        backgroundThread = new HandlerThread("Camerabackground");
        backgroundThread.start();
        backgroundHandler = new Handler(backgroundThread.getLooper());
    }

    public void stopBackgroundThread() {
        if (backgroundThread != null) {
            backgroundThread.quitSafely();
            try {
                backgroundThread.join();
                backgroundThread = null;
                backgroundHandler = null;
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        }
    }

    public void transformTextures(int zoom) {
        // 0:noZoom 1:focus 2:pointing
        Matrix matrix1 = new Matrix();
        Matrix matrix2 = new Matrix();

        // float centerX = viewWidth /2f;
        // float centerY = viewHeight /2f;
        //
        float s = 1f;
        if (zoom == 2) {
            s = 4f;
        }
        // プレビューの台形補正 (筐体の中のカメラの向きで決まるので端末ごとに違う)
        float ratio1 = (float) profile.keystone();
        float ratio2 = (float) profile.stretch();
        float ratio3 = 0.86667f;
        float w = tv1.getWidth();
        float h = tv1.getHeight();

        float[] src = {
                0, 0,
                w, 0,
                w, h,
                0, h
        };

        float h2 = ratio1 * ratio2 * w;
        float[] dst = {
                w / 2.0F - s * ratio1 * w / 2, 0,
                w / 2.0F + s * ratio1 * w / 2, 0,
                w / 2.0F + s * w / 2, s * h2,
                w / 2.0F - s * w / 2, s * h2
        };
        matrix1.setPolyToPoly(src, 0, dst, 0, 4);
        // matrix1.postTranslate(s*-(1-ratio3)*w/2, s*-(h2-h));
        matrix1.postTranslate(0, -(s * h2 - h));
        // matrix1.postTranslate(0, s*-h*0.9F);
        tv1.setTransform(matrix1);

        float s2 = 15;
        w = tv2.getWidth();
        h = tv2.getHeight();
        src = new float[] {
                0, 0,
                w, 0,
                w, h,
                0, h
        };
        if (zoom == 1) {
            // なぜかRectで移動したズームができないので，zoomingのときは一番うえまで使う
            h2 = h * 2;
            dst = new float[] {
                    w / 2.0f - s2 * w / 2, 0,
                    w / 2.0f + s2 * w / 2, 0,
                    w / 2.0f + s2 * w / 2, h2,
                    w / 2.0f - s2 * w / 2, h2
            };
            matrix2.setPolyToPoly(src, 0, dst, 0, 4);
            matrix2.postTranslate(0, 300);
        } else {
            h2 = h * 4;
            dst = new float[] {
                    w / 2.0f - s2 * w / 2, 0,
                    w / 2.0f + s2 * w / 2, 0,
                    w / 2.0f + s2 * w / 2, h2,
                    w / 2.0f - s2 * w / 2, h2
            };
            matrix2.setPolyToPoly(src, 0, dst, 0, 4);
            // matrix2.postTranslate(s*-(1-ratio3)*w/2 - s*w*(s2-1)/2, s*-(h2-h)*0.3f);
            matrix2.postTranslate(0, -(h2 - h) * 0.3f);
        }

        tv2.setTransform(matrix2);
    }

    /**
     * A native method that is implemented by the 'simple_spectroscope' native
     * library,
     * which is packaged with this application.
     */
    public native void prepare(int width, int height);

    public native String accumulateImg(ByteBuffer buff, int rowStride, int bufferSize);

    // public native byte[] processImg(String filepath);
    public native String saveImg(int fdTiff, int fdPng, int cfa);
}

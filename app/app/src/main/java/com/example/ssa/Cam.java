// SPDX-License-Identifier: MIT
// Copyright © 2026 Tsuyoshi Kobayashi(legrs4073)
package com.example.ssa;

import java.time.Instant;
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
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.SeekBar;
import android.widget.TextView;

import com.example.ssa.databinding.ActivityCapBinding;
import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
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
    private boolean isCapturing = false;

    private boolean focus_lock = false;

    private int sequenceLength = 1;
    private String sequenceName = "test";
    private int currentCount = 0;

    // constructor
    public Cam(Activity activity, String camId, SoundPool soundPool, int alarmSound, int shatterSound) {
        this.activity = activity;
        this.camId = camId;
        this.soundPool = soundPool;
        this.alarmSound = alarmSound;
        this.shatterSound = shatterSound;
        this.doPreview = false;
    }

    public Cam(Activity activity, String camId, SoundPool soundPool, int alarmSound, int shatterSound, TextureView tv1,
            TextureView tv2) {
        this.activity = activity;
        this.camId = camId;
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

    public static Uri getUri(Activity activity, String path, String name, String type, ContentResolver resolver,
            ContentValues values) {
        Uri collection = MediaStore.Files.getContentUri("external");
        Uri uri = null;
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
                Log.d("a", "ありましたよっ！");
                long id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID));
                // exsists
                uri = ContentUris.withAppendedId(collection, id);
            } else {
                Log.d("a", "な、ないです…");
            }

        }

        if (uri == null) {
            // does not exsists
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, type);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, path);
            uri = activity.getContentResolver().insert(MediaStore.Files.getContentUri("external"), values);
        }
        return uri;
    }

    private void setup() {
        CameraManager manager = (CameraManager) activity.getSystemService(Context.CAMERA_SERVICE);
        try {

            camCharacteristics = manager.getCameraCharacteristics(camId);
            StreamConfigurationMap map = camCharacteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            maxZoom = camCharacteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            Log.d("a", "maxzoom :" + maxZoom); // 8.0
            Size[] rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR);
            Size largestRaw = rawSizes[0];
            for (Size s : rawSizes) {
                if (s.getWidth() * s.getHeight() > largestRaw.getWidth() * largestRaw.getHeight())
                    largestRaw = s;
            }
            maxW = largestRaw.getWidth();
            maxH = largestRaw.getHeight();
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
            manager.openCamera(camId, stateCallback, backgroundHandler);
        } catch (SecurityException e) {
            e.printStackTrace();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public void closeCam() {
        Log.v("a", "closeCam()");
        // 連射中に画面を離れたら、そこまでで打ち切る (撮れた分と記録は残す)
        abortBurst("interrupted (camera closed)");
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
                            long maxExpo = camCharacteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                                    .getUpper();
                            long minExpo = camCharacteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                                    .getLower();
                            Log.d("a", "max expose time : " + maxExpo + "min expose time : " + minExpo);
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

    // iso 50,64,80,100,
    // 125,160,200,250,
    // 320,400,500,640,
    // 800,1600,3200
    public void changeValueOfPreview(int iso, float fd, long expo, int zoom) {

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
            Rect sensorRect = camCharacteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            if (zoom == 0) {
                transformTextures(0);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    capRequestBuilder.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1.0f);
                }
                capRequestBuilder.set(CaptureRequest.SCALER_CROP_REGION, sensorRect);
            } else if (zoom == 1) {
                transformTextures(1);
                int cropW = sensorRect.width() / 4;
                // int cropH = cropW * maxH/maxW;
                int cropH = sensorRect.height() / 4;
                int cropX = (sensorRect.width() - cropW) / 2;
                int cropY = (int) (0.4F * (float) sensorRect.height() - (float) cropH / 2.0F);

                Log.d("a", String.format("%d,%d,%d,%d", cropX, cropY, cropX + cropW, cropY + cropH));

                Rect zoomRect = new Rect(cropX, cropY, cropX + cropW, cropY + cropH);

                // capRequestBuilder.set(CaptureRequest.CONTROL_ZOOM_RATIO, 3.0f);
                // capRequestBuilder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                // CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
                capRequestBuilder.set(CaptureRequest.SCALER_CROP_REGION, zoomRect);
            }
        }

        // preview
        try {
            capSession.setRepeatingRequest(capRequestBuilder.build(), null, backgroundHandler);
        } catch (CameraAccessException e) {
            e.printStackTrace();
        }
    }

public void startCaptureSession(long expo, int iso, float fd, int qty, String name, TextView indicator) {
        if (camDev == null)
            return;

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
        }

        isCapturing = true;
        capture();

    }

    private void capture() {
        if (sequenceLength <= currentCount) {

            // end of capture sequence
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

            try {
                if (uriCsv != null && uriTiff != null && uriPng != null) {
                    // csv(metadata)
                    try (OutputStream output = activity.getContentResolver().openOutputStream(uriCsv)) {

                        String metadata = String.format("%s, %s,  ISO %d, fd %f, %d msec * %d ", sequenceName,
                                Instant.now().toString(), iso, fd, expo, sequenceLength);

                        output.write(metadata.getBytes("UTF-8"));

                        valuesCsv.clear();
                        valuesCsv.put(MediaStore.MediaColumns.IS_PENDING, 0);
                        resolver.update(uriCsv, valuesCsv, null, null);

                        Log.d("a", "csv saved at " + uriCsv.toString());
                    } catch (IOException e) {
                        e.printStackTrace();
                        resolver.delete(uriCsv, null, null);
                    }
                    // imgs
                    ParcelFileDescriptor pfdTiff = resolver.openFileDescriptor(uriTiff, "w");
                    ParcelFileDescriptor pfdPng = resolver.openFileDescriptor(uriPng, "w");
                    if (pfdTiff != null && pfdPng != null) {
                        Log.d("a_saveImg", saveImg(pfdTiff.getFd(), pfdPng.getFd()));
                        pfdTiff.close();
                        pfdPng.close();

                        valuesTiff.clear();
                        valuesTiff.put(MediaStore.MediaColumns.IS_PENDING, 0);
                        resolver.update(uriTiff, valuesTiff, null, null);
                        valuesPng.clear();
                        valuesPng.put(MediaStore.MediaColumns.IS_PENDING, 0);
                        resolver.update(uriPng, valuesPng, null, null);

                        Log.d("a", "saved");

                    }

                }
            } catch (IOException e) {
                e.printStackTrace();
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
                    String message = String.format("Capture Sequence completed!\nSequence: %s, \nExposure: %d ms, ISO: %d, Focus: %f\n%d/%d done",
                             sequenceName, expo, iso, fd, currentCount, sequenceLength);
                    setStatus(StatusType.SUCCESS, message, captureStatusIcon, indicator);

                    // Context 経由で Activity から CAPTURE ボタンを取得して透明度を戻す
                    if (indicator.getContext() instanceof Activity) {
                        Activity activity = (Activity) indicator.getContext();
                        Button capBtn = activity.findViewById(R.id.cap);

                        if (capBtn != null) {
                            capBtn.setAlpha(1.0f); // ボタンの透明度を元に戻す
                            capBtn.setEnabled(true); // もし無効化（Disabled）していた場合はタップ可能に戻す
                        }
                    }
                }
            });
            Log.d("a", "capture sequence done !");
        } else {
            indicator.post(new Runnable() {
                @Override
                public void run() {
                    String message = String.format("Capturing…\nSequence: %s, \nExposure: %d ms, ISO: %d, Focus: %f\n%d/%d done", sequenceName, expo, iso, fd, currentCount, sequenceLength);
                    setStatus(StatusType.LOADING, message, captureStatusIcon, indicator);

                }
            });
            try {
                capSession.capture(capSequenceBuilder.build(), capCallback, backgroundHandler);
                Log.d("a", "start capture No." + currentCount);
            } catch (CameraAccessException e) {
                e.printStackTrace();
            }
        }
        return;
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

    private TotalCaptureResult lastCapResult;

    private final CameraCaptureSession.CaptureCallback capCallback = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(@NonNull CameraCaptureSession session, @NonNull CaptureRequest request,
                @NonNull TotalCaptureResult result) {
            super.onCaptureCompleted(session, request, result);

            lastCapResult = result;

        }
    };
    private final ImageReader.OnImageAvailableListener onRawImageAvailableListener = new ImageReader.OnImageAvailableListener() {
        @Override
        public void onImageAvailable(ImageReader reader) { // ?キャプチャ？
            Log.v("a", "img available");
            if (burstActive) {
                onBurstImageAvailable(reader);
                return;
            }
            Image img = null;

            img = reader.acquireNextImage();

            if (lastCapResult != null) {
                Log.d("a", "end capture No." + currentCount);
                // left vol. right vol. priority loop speed
                soundPool.play(shatterSound, 1.0f, 1.0f, 0, 0, 1);

                saveDNG(img, lastCapResult);
                Image.Plane plane = img.getPlanes()[0];
                ByteBuffer buff = plane.getBuffer();

                // accumulate with OpenCVc++
                Log.d("a", accumulateImg(buff, plane.getRowStride(), buff.remaining()));
                currentCount++;

                indicator.post(new Runnable() {
                    @Override
                    public void run() {
                        String message = String.format("Capturing…\n%s, \n%d ms, %d, %f\n%d/%d done", sequenceName,
                                expo, iso, fd, currentCount, sequenceLength);
                        setStatus(StatusType.LOADING, message, captureStatusIcon, indicator);
                    }
                });

                if (img != null) {
                    img.close();
                }

                backgroundHandler.postDelayed(() -> capture(), 1000);

            } else {
                Log.d("a", "img is null");
                indicator.post(new Runnable() {
                    @Override
                    public void run() {
                        String message = "obtained NULL IMAGE. Please try again.";
                        setStatus(StatusType.ERROR, message, captureStatusIcon, indicator);
                        capture();
                    }
                });
            }

        }
    };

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
            Log.d("a_saveImg", saveImg(pfdTiff.getFd(), pfdJpg.getFd()));
        }

        // metadata.csv の 1 行目 (CSV 化で 1 行目にそのまま写される)
        ContentValues valuesCsv = new ContentValues();
        Uri uriCsv = getUri(activity, dir, "metadata.csv", "text/csv", resolver, valuesCsv);
        if (uriCsv == null)
            throw new IOException("could not create metadata.csv");
        try (OutputStream output = resolver.openOutputStream(uriCsv, "wt")) {
            output.write(BurstPlan.metadataLine(name, start, burstIso, burstFd, burstExpoNs).getBytes("UTF-8"));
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

        //// search whether same file exsists.
        // try(Cursor c = resolver.query(collection,new
        //// String[]{MediaStore.MediaColumns._ID},selection,selectionArgs,null)){
        // if(c != null && c.moveToFirst()){
        // long id = c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID));
        // // exsists
        // uri = ContentUris.withAppendedId(collection, id);
        // }
        // }
        //

        // if(uri == null){
        // // does not exsists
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
            camDev = cam;
            if (doPreview) {
                createCamPreviewSession();

            }
        }

        @Override
        public void onDisconnected(@NonNull CameraDevice cam) {
            cam.close();
        }

        @Override
        public void onError(@NonNull CameraDevice cam, int error) {
            cam.close();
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
                transformTextures(0);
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
        float ratio1 = 3.79668f;
        float ratio2 = 1.05125f;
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
    public native String saveImg(int fdTiff, int fdPng);
}

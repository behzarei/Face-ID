package com.faceid.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.graphics.Typeface;
import android.hardware.Camera;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.webkit.WebViewAssetLoader;

public class MainActivity extends Activity {
    private WebView web;
    private PermissionRequest pending;
    private SharedPreferences sp;
    private String startUrl;

    // ---------- Native camera (old Camera API: works on boards where the WebView camera crashes) ----------
    private Camera cam;
    private SurfaceTexture camTexture;
    private volatile byte[] lastJpeg;
    private volatile int frameSeq = 0;
    private long lastEncode = 0;
    private boolean nativeWanted = false;
    private int nativeIdx = 0;
    private int prevW = 640, prevH = 480;

    private String openCamera(int idx) throws java.io.IOException {
        stopNativeCamera();
        int n = Camera.getNumberOfCameras();
        if (n == 0) return "No camera found";
        List<Integer> order = new ArrayList<Integer>();      // front cameras first
        Camera.CameraInfo info = new Camera.CameraInfo();
        for (int i = 0; i < n; i++) { Camera.getCameraInfo(i, info); if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) order.add(i); }
        for (int i = 0; i < n; i++) { Camera.getCameraInfo(i, info); if (info.facing != Camera.CameraInfo.CAMERA_FACING_FRONT) order.add(i); }
        int real = order.get(((idx % n) + n) % n);
        appendLog("NATIVE CAMERA: opening camera " + real + " of " + n);
        cam = Camera.open(real);
        Camera.Parameters p = cam.getParameters();
        Camera.Size best = null;
        for (Camera.Size sz : p.getSupportedPreviewSizes()) {
            if (best == null || Math.abs(sz.width - 640) + Math.abs(sz.height - 480) < Math.abs(best.width - 640) + Math.abs(best.height - 480)) best = sz;
        }
        try {
            if (best != null) p.setPreviewSize(best.width, best.height);
            p.setPreviewFormat(ImageFormat.NV21);
            cam.setParameters(p);
        } catch (Throwable t) { appendLog("NATIVE CAMERA: setParameters failed: " + t); }
        camTexture = new SurfaceTexture(10);
        cam.setPreviewTexture(camTexture);
        cam.setPreviewCallback(new Camera.PreviewCallback() {
            public void onPreviewFrame(byte[] data, Camera c) {
                long now = System.currentTimeMillis();
                if (now - lastEncode < 60) return;
                lastEncode = now;
                try {
                    YuvImage yuv = new YuvImage(data, ImageFormat.NV21, prevW, prevH, null);
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    yuv.compressToJpeg(new Rect(0, 0, prevW, prevH), 75, out);
                    lastJpeg = out.toByteArray();
                    frameSeq++;
                } catch (Throwable t) { appendLog("NATIVE CAMERA: frame error " + t); }
            }
        });
        cam.setErrorCallback(new Camera.ErrorCallback() {
            public void onError(int error, Camera c) {
                appendLog("NATIVE CAMERA: error code " + error + (error == Camera.CAMERA_ERROR_SERVER_DIED ? " (camera server died)" : ""));
            }
        });
        cam.startPreview();
        nativeWanted = true; nativeIdx = idx;
        Camera.Size cs = cam.getParameters().getPreviewSize();
        prevW = cs.width; prevH = cs.height;
        appendLog("NATIVE CAMERA: preview started " + cs.width + "x" + cs.height);
        return null;
    }

    private void stopNativeCamera() {
        if (cam != null) {
            try { cam.setPreviewCallback(null); cam.stopPreview(); } catch (Throwable ignore) { }
            try { cam.release(); } catch (Throwable ignore) { }
            cam = null;
        }
        if (camTexture != null) { try { camTexture.release(); } catch (Throwable ignore) { } camTexture = null; }
    }

    private String startNativeCamera(final int idx) {
        final String[] result = {"timeout (camera did not answer in 8 s)"};
        final CountDownLatch latch = new CountDownLatch(1);
        runOnUiThread(new Runnable() {
            public void run() {
                try { String r = openCamera(idx); result[0] = r == null ? "" : r; }
                catch (Throwable t) { appendLog("NATIVE CAMERA ERROR: " + Log.getStackTraceString(t)); result[0] = "camera error: " + t; }
                latch.countDown();
            }
        });
        try { latch.await(8, TimeUnit.SECONDS); } catch (InterruptedException ignore) { }
        return result[0];
    }

    // Everything the page / app reports is written to storage immediately, so after a crash
    // the next start can show what happened last.
    private synchronized void appendLog(String line) {
        String old = sp.getString("log", "");
        String all = old + line + "\n";
        if (all.length() > 8000) all = all.substring(all.length() - 8000);
        sp.edit().putString("log", all).commit();
    }

    // Two independent settings, saved on the device:
    //   camera: "browser" (WebView camera) or "native" (the app's own Camera API)
    //   gpu:    true (WebGL, fast) or false (CPU, slow but safest)
    // Rockchip boards start with the native camera, because the WebView camera crashes there.
    private static final String BASE = "https://appassets.androidplatform.net/assets/index.html";
    private boolean isBoard() {
        String h = (Build.HARDWARE + " " + Build.MANUFACTURER + " " + Build.BOARD).toLowerCase();
        return h.contains("rockchip") || h.contains("rk3") || h.contains("rk35");
    }
    private String getCam() { return sp.getString("cam", isBoard() ? "native" : "browser"); }
    private boolean getGpu() { return sp.getBoolean("gpu", true); }
    private String buildUrl() { return BASE + "?cam=" + getCam() + "&gpu=" + (getGpu() ? 1 : 0); }
    // After a crash: first switch to the app camera, then to the CPU engine. false = nothing left to try.
    private boolean degrade() {
        if (getCam().equals("browser")) { sp.edit().putString("cam", "native").commit(); return true; }
        if (getGpu()) { sp.edit().putBoolean("gpu", false).commit(); return true; }
        return false;
    }

    private class Bridge {
        @JavascriptInterface public void cameraStarting() { sp.edit().putBoolean("pending", true).commit(); }
        @JavascriptInterface public void ready() { sp.edit().putBoolean("pending", false).commit(); appendLog("READY: first face detection worked"); }
        @JavascriptInterface public void log(String line) { appendLog(line); }
        @JavascriptInterface public void setMode(String cam, boolean gpu) {
            sp.edit().putString("cam", cam).putBoolean("gpu", gpu).putBoolean("pending", false).commit();
            appendLog("MODE changed: camera=" + cam + " engine=" + (gpu ? "gpu" : "cpu"));
            nativeWanted = false;
            runOnUiThread(new Runnable() { public void run() { stopNativeCamera(); web.loadUrl(buildUrl()); } });
        }
        @JavascriptInterface public int camCount() { try { return Camera.getNumberOfCameras(); } catch (Throwable t) { return 0; } }
        @JavascriptInterface public String camStart(int idx) { return startNativeCamera(idx); }
        @JavascriptInterface public void camStop() { nativeWanted = false; runOnUiThread(new Runnable() { public void run() { stopNativeCamera(); } }); }
        @JavascriptInterface public int frameSeq() { return frameSeq; }
        @JavascriptInterface public String getFrame() { byte[] j = lastJpeg; return j == null ? "" : Base64.encodeToString(j, Base64.NO_WRAP); }
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        sp = getSharedPreferences("faceid", MODE_PRIVATE);

        // Remember Java crashes
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    appendLog("JAVA CRASH: " + Log.getStackTraceString(e));
                    sp.edit().putBoolean("report", true).commit();
                } catch (Throwable ignore) { }
                if (prev != null) prev.uncaughtException(t, e);
            }
        });

        boolean wasPending = sp.getBoolean("pending", false);
        boolean needReport = wasPending || sp.getBoolean("running", false) || sp.getBoolean("report", false);
        String prevLog = sp.getString("log", "");
        if (wasPending) {                                // last run died while starting the camera
            degrade();
            sp.edit().putBoolean("pending", false).commit();
        }
        sp.edit().putString("log", "").putBoolean("running", true).putBoolean("report", false).commit();

        String info = "Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ") " + Build.MANUFACTURER + " "
                + Build.MODEL + " hw=" + Build.HARDWARE + " abi=" + Build.SUPPORTED_ABIS[0] + " | camera=" + getCam() + " engine=" + (getGpu() ? "gpu" : "cpu");
        if (Build.VERSION.SDK_INT >= 26) {
            try { PackageInfo pi = WebView.getCurrentWebViewPackage(); if (pi != null) info += " | WebView " + pi.packageName + " " + pi.versionName; }
            catch (Throwable ignore) { }
        }
        appendLog("APP: " + info);

        WebView.setWebContentsDebuggingEnabled(true);     // lets chrome://inspect on a PC profile the page
        web = new WebView(this);
        setContentView(web);
        web.addJavascriptInterface(new Bridge(), "Android");

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);                    // saved faces (localStorage)
        s.setMediaPlaybackRequiresUserGesture(false);

        // Serve the page from https://appassets.androidplatform.net so the camera is allowed
        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return loader.shouldInterceptRequest(r.getUrl());
            }
            @Override
            public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                // The web engine crashed (graphics driver, memory...). Do not crash the app:
                // go one safe level up and start again.
                appendLog("WEB ENGINE CRASHED: didCrash=" + d.didCrash());
                sp.edit().putBoolean("pending", false).putBoolean("report", true).commit();
                if (!degrade()) {
                    Toast.makeText(MainActivity.this, "The web engine keeps crashing on this device.", Toast.LENGTH_LONG).show();
                    finish();
                } else {
                    recreate();
                }
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest req) {
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                            req.grant(req.getResources());
                        } else {
                            pending = req;
                            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
                        }
                    }
                });
            }
            @Override
            public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
                if (m.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR)
                    appendLog("CONSOLE ERROR: " + m.message());
                return super.onConsoleMessage(m);
            }
        });

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);

        startUrl = buildUrl();
        if (needReport && prevLog.length() > 0) showReport(prevLog);
        else web.loadUrl(startUrl);
    }

    // Text box with what happened during the last run (select / copy / screenshot it)
    private void showReport(final String text) {
        final String shown = "(If you only closed the app normally, ignore this.)\n"
                + "What happened during the last run:\n\n" + text;
        TextView tv = new TextView(this);
        tv.setText(shown);
        tv.setTextIsSelectable(true);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(11);
        tv.setPadding(24, 16, 24, 16);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("Report from the last run")
                .setView(sv)
                .setPositiveButton("Continue", null)
                .setNeutralButton("Copy", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        cm.setPrimaryClip(ClipData.newPlainText("FaceID report", shown));
                        Toast.makeText(MainActivity.this, "Copied", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Use app camera", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        sp.edit().putString("cam", "native").commit();
                        startUrl = buildUrl();
                    }
                })
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    public void onDismiss(DialogInterface d) { web.loadUrl(startUrl); }
                })
                .show();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (pending != null) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) pending.grant(pending.getResources());
            else pending.deny();
            pending = null;
        }
        if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) web.reload();
    }

    @Override
    protected void onPause() { appendLog("LIFECYCLE: onPause"); super.onPause(); }

    @Override
    protected void onStop() { appendLog("LIFECYCLE: onStop (camera released)"); stopNativeCamera(); super.onStop(); }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) { appendLog("LIFECYCLE: window focus " + hasFocus); super.onWindowFocusChanged(hasFocus); }

    @Override
    public void onConfigurationChanged(Configuration c) { appendLog("LIFECYCLE: configuration changed"); super.onConfigurationChanged(c); }

    @Override
    protected void onResume() {
        super.onResume();
        appendLog("LIFECYCLE: onResume");
        if (nativeWanted && cam == null) { try { openCamera(nativeIdx); } catch (Throwable t) { appendLog("NATIVE CAMERA resume error: " + t); } }
    }

    @Override
    protected void onDestroy() {
        stopNativeCamera();
        sp.edit().putBoolean("running", false).commit();   // normal exit
        if (web != null) web.destroy();
        super.onDestroy();
    }
}

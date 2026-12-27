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
import android.graphics.Typeface;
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

    // Everything the page / app reports is written to storage immediately, so after a crash
    // the next start can show what happened last.
    private synchronized void appendLog(String line) {
        String old = sp.getString("log", "");
        String all = old + line + "\n";
        if (all.length() > 8000) all = all.substring(all.length() - 8000);
        sp.edit().putString("log", all).commit();
    }

    // Safe level: 0 = normal, 1 = CPU backend, 2 = CPU + plain camera settings.
    // It goes up by one each time the app crashes while starting the camera.
    private class Bridge {
        @JavascriptInterface public void cameraStarting() { sp.edit().putBoolean("pending", true).commit(); }
        @JavascriptInterface public void ready() { sp.edit().putBoolean("pending", false).commit(); appendLog("READY: first face detection worked"); }
        @JavascriptInterface public void log(String line) { appendLog(line); }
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

        int level = sp.getInt("level", 0);
        boolean wasPending = sp.getBoolean("pending", false);
        boolean needReport = wasPending || sp.getBoolean("running", false) || sp.getBoolean("report", false);
        String prevLog = sp.getString("log", "");
        if (wasPending) {                                // last run died while starting the camera
            level = Math.min(2, level + 1);
            sp.edit().putInt("level", level).putBoolean("pending", false).commit();
        }
        sp.edit().putString("log", "").putBoolean("running", true).putBoolean("report", false).commit();

        String info = "Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ") " + Build.MANUFACTURER + " "
                + Build.MODEL + " hw=" + Build.HARDWARE + " abi=" + Build.SUPPORTED_ABIS[0] + " | safe level " + level;
        if (Build.VERSION.SDK_INT >= 26) {
            try { PackageInfo pi = WebView.getCurrentWebViewPackage(); if (pi != null) info += " | WebView " + pi.packageName + " " + pi.versionName; }
            catch (Throwable ignore) { }
        }
        appendLog("APP: " + info);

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
                int lvl = sp.getInt("level", 0);
                sp.edit().putBoolean("pending", false).putBoolean("report", true).commit();
                if (lvl >= 2) {
                    Toast.makeText(MainActivity.this, "The web engine keeps crashing on this device.", Toast.LENGTH_LONG).show();
                    finish();
                } else {
                    sp.edit().putInt("level", lvl + 1).commit();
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

        final String url = "https://appassets.androidplatform.net/assets/index.html?safe=" + level;
        if (needReport && prevLog.length() > 0) showReport(prevLog, url);
        else web.loadUrl(url);
    }

    // Text box with what happened during the last run (select / copy / screenshot it)
    private void showReport(final String text, final String url) {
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
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    public void onDismiss(DialogInterface d) { web.loadUrl(url); }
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
    protected void onDestroy() {
        sp.edit().putBoolean("running", false).commit();   // normal exit
        if (web != null) web.destroy();
        super.onDestroy();
    }
}

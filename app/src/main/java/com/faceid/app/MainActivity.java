package com.faceid.app;

import android.Manifest;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Bundle;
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
import android.widget.Toast;
import androidx.webkit.WebViewAssetLoader;

public class MainActivity extends Activity {
    private WebView web;
    private PermissionRequest pending;
    private SharedPreferences sp;

    // Safe level: 0 = normal, 1 = CPU backend, 2 = CPU + plain camera settings.
    // It goes up by one each time the app crashes while starting the camera.
    private class Bridge {
        @JavascriptInterface public void cameraStarting() { sp.edit().putBoolean("pending", true).commit(); }
        @JavascriptInterface public void ready() { sp.edit().putBoolean("pending", false).commit(); }
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        sp = getSharedPreferences("faceid", MODE_PRIVATE);
        int level = sp.getInt("level", 0);
        if (sp.getBoolean("pending", false)) {          // last run died while starting the camera
            level = Math.min(2, level + 1);
            sp.edit().putInt("level", level).putBoolean("pending", false).commit();
        }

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
                int lvl = sp.getInt("level", 0);
                sp.edit().putBoolean("pending", false).commit();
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
        });

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html?safe=" + level);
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
    protected void onDestroy() { if (web != null) web.destroy(); super.onDestroy(); }
}

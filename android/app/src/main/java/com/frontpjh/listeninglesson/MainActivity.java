package com.frontpjh.listeninglesson;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 화면(WebView, assets/index.html)과 재생 서비스(TtsService)를 이어 주는 액티비티.
 * 레슨 데이터는 GitHub 저장소의 data/lessons.json에서 받아와 기기에 저장(캐시)합니다.
 */
public class MainActivity extends Activity {

    static final String DATA_URL =
            "https://raw.githubusercontent.com/FRONT-PJH/listeningLesson/main/data/lessons.json";
    private static final String CACHE_FILE = "lessons.json";

    private WebView web;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.parseColor("#070B10"));
        getWindow().setNavigationBarColor(Color.parseColor("#070B10"));

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }

        // 앱이 화면에 있을 때 서비스를 미리 띄워 둡니다(TTS 엔진 준비 시간 확보).
        startService(new Intent(this, TtsService.class));

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#070B10"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setTextZoom(100);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "Native");
        setContentView(web);

        TtsService.listener = json -> runOnUiThread(() -> callJs("window.onNative&&window.onNative(" + json + ")"));
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 휴대폰 음성 설정에서 목소리를 내려받고 돌아온 경우 목록을 새로 고칩니다.
        TtsService sv = service();
        if (sv != null) sv.refreshVoices();
    }

    @Override
    protected void onDestroy() {
        TtsService.listener = null;
        if (web != null) web.destroy();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        // 화면 안에서 뒤로 갈 곳(본문 보기 등)이 있으면 그걸 먼저 처리, 없으면 앱을 뒤로 보냄(재생은 계속)
        web.evaluateJavascript("(window.onBack&&window.onBack())?'1':'0'", v -> {
            if (!"\"1\"".equals(v)) moveTaskToBack(true);
        });
    }

    private void callJs(String code) {
        if (web != null) web.evaluateJavascript(code, null);
    }

    private TtsService service() {
        return TtsService.instance;
    }

    private String readCache() {
        File f = new File(getFilesDir(), CACHE_FILE);
        if (!f.exists()) return "";
        try (InputStream in = new FileInputStream(f)) {
            return new String(readAll(in), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private void writeCache(String body) {
        File tmp = new File(getFilesDir(), CACHE_FILE + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.renameTo(new File(getFilesDir(), CACHE_FILE));
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    /** index.html의 자바스크립트가 부르는 함수들 (window.Native.xxx) */
    class Bridge {

        @JavascriptInterface
        public String loadCache() {
            return readCache();
        }

        /** APK 안에 함께 넣은 레슨(빌드 시 data/lessons.json 복사) */
        @JavascriptInterface
        public String loadBundled() {
            try (InputStream in = getAssets().open("lessons.json")) {
                return new String(readAll(in), StandardCharsets.UTF_8);
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void refresh() {
            new Thread(() -> {
                HttpURLConnection c = null;
                try {
                    URL url = new URL(DATA_URL + "?t=" + System.currentTimeMillis());
                    c = (HttpURLConnection) url.openConnection();
                    c.setConnectTimeout(10000);
                    c.setReadTimeout(20000);
                    c.setRequestProperty("Cache-Control", "no-cache");
                    int code = c.getResponseCode();
                    if (code != 200) throw new java.io.IOException("HTTP " + code);
                    String body;
                    try (InputStream in = c.getInputStream()) {
                        body = new String(readAll(in), StandardCharsets.UTF_8);
                    }
                    if (!body.trim().startsWith("[")) throw new java.io.IOException("형식 오류");
                    writeCache(body);
                    String quoted = JSONObject.quote(body);
                    runOnUiThread(() -> callJs("window.onLessons&&window.onLessons(" + quoted + ")"));
                } catch (Exception e) {
                    String msg = JSONObject.quote(String.valueOf(e.getMessage()));
                    runOnUiThread(() -> callJs("window.onLessonsError&&window.onLessonsError(" + msg + ")"));
                } finally {
                    if (c != null) c.disconnect();
                }
            }).start();
        }

        @JavascriptInterface
        public void play(String json) {
            runOnUiThread(() -> {
                TtsService sv = service();
                if (sv != null) {
                    sv.play(json);
                } else {
                    TtsService.pendingPlay = json;
                    startService(new Intent(MainActivity.this, TtsService.class));
                }
            });
        }

        @JavascriptInterface
        public void pause() {
            runOnUiThread(() -> { TtsService sv = service(); if (sv != null) sv.pausePlayback(); });
        }

        @JavascriptInterface
        public void resume() {
            runOnUiThread(() -> { TtsService sv = service(); if (sv != null) sv.resumePlayback(); });
        }

        @JavascriptInterface
        public void stop() {
            runOnUiThread(() -> { TtsService sv = service(); if (sv != null) sv.stopPlayback(); });
        }

        @JavascriptInterface
        public void nextSection() {
            runOnUiThread(() -> { TtsService sv = service(); if (sv != null) sv.nextSection(); });
        }

        @JavascriptInterface
        public void prevSection() {
            runOnUiThread(() -> { TtsService sv = service(); if (sv != null) sv.prevSection(); });
        }

        @JavascriptInterface
        public void setRate(float r) {
            runOnUiThread(() -> { TtsService sv = service(); if (sv != null) sv.setRate(r); });
        }

        @JavascriptInterface
        public void setAutoNext(boolean v) {
            runOnUiThread(() -> { TtsService sv = service(); if (sv != null) sv.setAutoNext(v); });
        }

        /** 고를 수 있는 TTS 엔진·한국어 목소리 목록(JSON). 엔진 준비 전이면 {"ready":false} */
        @JavascriptInterface
        public String getVoices() {
            TtsService sv = service();
            return sv != null ? sv.voicesJson() : "{\"ready\":false}";
        }

        /** 목소리를 바꾸고 기억합니다(다음 실행 때도 유지). */
        @JavascriptInterface
        public void setVoice(String engine, String voiceName) {
            runOnUiThread(() -> { TtsService sv = service(); if (sv != null) sv.setVoice(engine, voiceName); });
        }

        @JavascriptInterface
        public String getState() {
            TtsService sv = service();
            return sv != null ? sv.stateJson() : "{\"type\":\"state\",\"state\":\"idle\"}";
        }

        @JavascriptInterface
        public String getHeard() {
            return TtsService.getHeard(MainActivity.this);
        }

        @JavascriptInterface
        public void setHeard(String json) {
            TtsService.setHeard(MainActivity.this, json);
        }

        @JavascriptInterface
        public String getPos() {
            return TtsService.prefs(MainActivity.this).getString("pos", "");
        }

        @JavascriptInterface
        public String getVersion() {
            try {
                return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void openTtsSettings() {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent("com.android.settings.TTS_SETTINGS"));
                } catch (Exception ignored) { }
            });
        }
    }
}

package com.kvartet.webplayer;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

public class MainActivity extends Activity {

    private static final String START_URL = "https://open.spotify.com/";

    private static final String DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private final Handler main = new Handler(Looper.getMainLooper());

    private String mobileUa;
    private String bridgeJs = "";
    private WebView webView;

    private AudioManager audioManager;
    private long audioCallbackRegisteredAt;
    private volatile boolean playingNow;
    private long lastPlayingAt;
    private long pausedByUnplugAt;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);

        mobileUa = WebSettings.getDefaultUserAgent(this)
                .replace("; wv", "")
                .replaceAll("Version/\\d+\\.\\d+ ", "");
        bridgeJs = readAsset("bridge.js");

        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        setContentView(webView);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUserAgentString(DESKTOP_UA);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setJavaScriptCanOpenWindowsAutomatically(true);

        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(s, Collections.emptySet());
        }

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(webView, true);

        // Мост страница <-> приложение (для плеера в шторке)
        webView.addJavascriptInterface(new JsBridge(), "WebPlayerBridge");
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(
                    webView, bridgeJs, Collections.singleton("https://open.spotify.com"));
        }

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                if (!"http".equals(scheme) && !"https".equals(scheme)) {
                    return true; // spotify:, intent: и т.п. игнорируем
                }
                String wantUa = isAuthHost(uri) ? mobileUa : DESKTOP_UA;
                if (!wantUa.equals(view.getSettings().getUserAgentString())) {
                    view.getSettings().setUserAgentString(wantUa);
                    view.loadUrl(uri.toString());
                    return true;
                }
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // Запасной вариант, если старый WebView не умеет document-start скрипты
                if (url != null && url.startsWith("https://open.spotify.com")) {
                    view.evaluateJavascript(bridgeJs, null);
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                for (String r : request.getResources()) {
                    if (PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(r)) {
                        request.grant(new String[]{PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID});
                        return;
                    }
                }
                request.deny();
            }
        });

        PlayerBridge.setController(this::runPageAction);

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            webView.loadUrl(START_URL);
        }

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }

        setupHeadphoneHandling();

        startForegroundService(new Intent(this, KeepAliveService.class));
    }

    // ---------- управление страницей ----------

    private void runPageAction(String action, double arg) {
        if (webView == null) return;
        String js = "window.__wpAction && window.__wpAction('" + action + "', " + arg + ");";
        main.post(() -> {
            if (webView != null) webView.evaluateJavascript(js, null);
        });
    }

    final class JsBridge {
        @JavascriptInterface
        public void update(String title, String artist, String art,
                           boolean playing, double duration, double position) {
            PlayerBridge.State st = new PlayerBridge.State();
            st.title = title == null ? "" : title;
            st.artist = artist == null ? "" : artist;
            st.artUrl = art == null ? "" : art;
            st.playing = playing;
            st.duration = duration;
            st.position = position;
            playingNow = playing;
            main.post(() -> {
                if (playing) lastPlayingAt = SystemClock.elapsedRealtime();
                PlayerBridge.publish(st);
            });
        }
    }

    // ---------- наушники ----------

    private final AudioDeviceCallback audioCallback = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
            // Сразу после регистрации система присылает уже подключённые устройства — пропускаем
            if (SystemClock.elapsedRealtime() - audioCallbackRegisteredAt < 1500) return;
            if (hasHeadphones(added)) resumeAfterRouteChange();
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
            // Пауза при отключении — через ACTION_AUDIO_BECOMING_NOISY
        }
    };

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                // Наушники отключили — ставим на паузу, чтобы не заорало в динамик
                pausedByUnplugAt = SystemClock.elapsedRealtime();
                PlayerBridge.send("pause");
            }
        }
    };

    private void setupHeadphoneHandling() {
        audioManager = getSystemService(AudioManager.class);
        audioCallbackRegisteredAt = SystemClock.elapsedRealtime();
        audioManager.registerAudioDeviceCallback(audioCallback, main);

        IntentFilter f = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(noisyReceiver, f, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(noisyReceiver, f);
        }
    }

    private static boolean hasHeadphones(AudioDeviceInfo[] devices) {
        for (AudioDeviceInfo d : devices) {
            if (!d.isSink()) continue;
            switch (d.getType()) {
                case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
                case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
                case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
                case AudioDeviceInfo.TYPE_USB_HEADSET:
                case AudioDeviceInfo.TYPE_BLE_HEADSET:
                case AudioDeviceInfo.TYPE_BLE_SPEAKER:
                    return true;
                default:
                    break;
            }
        }
        return false;
    }

    /** Наушники подключились во время игры — если плеер встал, запускаем снова. */
    private void resumeAfterRouteChange() {
        long now = SystemClock.elapsedRealtime();
        boolean wasPlaying = playingNow || (now - lastPlayingAt < 5000);
        boolean userUnplugged = now - pausedByUnplugAt < 10000 && !playingNow;
        if (!wasPlaying || userUnplugged) return;

        Runnable check = () -> {
            if (!playingNow) PlayerBridge.send("play");
        };
        main.postDelayed(check, 1200);
        main.postDelayed(check, 3000);
    }

    // ---------- прочее ----------

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString(StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean isAuthHost(Uri uri) {
        String h = uri.getHost();
        if (h == null) return false;
        return h.startsWith("accounts.")
                || h.startsWith("challenge.")
                || h.endsWith("google.com")
                || h.endsWith("facebook.com")
                || h.endsWith("apple.com");
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        webView.saveState(outState);
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
        // webView.onPause() специально не вызываем — иначе музыка встанет
    }

    @Override
    public void onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack();
        } else {
            moveTaskToBack(true);
        }
    }

    @Override
    protected void onDestroy() {
        PlayerBridge.setController(null);
        try { audioManager.unregisterAudioDeviceCallback(audioCallback); } catch (Exception ignored) {}
        try { unregisterReceiver(noisyReceiver); } catch (Exception ignored) {}
        stopService(new Intent(this, KeepAliveService.class));
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}

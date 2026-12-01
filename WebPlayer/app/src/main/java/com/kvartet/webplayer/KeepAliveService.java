package com.kvartet.webplayer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Держит процесс живым и показывает плеер в шторке / на экране блокировки. */
public class KeepAliveService extends Service implements PlayerBridge.Listener {

    private static final String CHANNEL_ID = "playback";
    private static final int NOTIF_ID = 1;

    static final String ACTION_PLAY = "com.kvartet.webplayer.PLAY";
    static final String ACTION_PAUSE = "com.kvartet.webplayer.PAUSE";
    static final String ACTION_NEXT = "com.kvartet.webplayer.NEXT";
    static final String ACTION_PREV = "com.kvartet.webplayer.PREV";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private NotificationManager nm;
    private MediaSession session;
    private PowerManager.WakeLock wakeLock;
    private boolean inForeground;

    // текущее отображаемое состояние
    private String title = "";
    private String artist = "";
    private boolean playing;
    private long durationMs = -1;
    private String artUrl = "";
    private Bitmap art;

    // для оценки, не уехала ли позиция
    private long posMs = -1;
    private long posAt;

    @Override
    public void onCreate() {
        super.onCreate();
        nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL_ID, "Плеер", NotificationManager.IMPORTANCE_LOW));

        PowerManager pm = getSystemService(PowerManager.class);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WebPlayer::playback");
        wakeLock.setReferenceCounted(false);

        session = new MediaSession(this, "WebPlayer");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { PlayerBridge.send("play"); }
            @Override public void onPause() { PlayerBridge.send("pause"); }
            @Override public void onStop() { PlayerBridge.send("pause"); }
            @Override public void onSkipToNext() { PlayerBridge.send("nexttrack"); }
            @Override public void onSkipToPrevious() { PlayerBridge.send("previoustrack"); }
            @Override public void onSeekTo(long pos) { PlayerBridge.send("seekto", pos / 1000.0); }
        });
        session.setSessionActivity(openAppIntent());
        applyPlaybackState();
        session.setActive(true);

        PlayerBridge.setListener(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!inForeground) {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, n);
            }
            inForeground = true;
            onState(PlayerBridge.lastState());
        }

        String a = intent != null ? intent.getAction() : null;
        if (ACTION_PLAY.equals(a)) PlayerBridge.send("play");
        else if (ACTION_PAUSE.equals(a)) PlayerBridge.send("pause");
        else if (ACTION_NEXT.equals(a)) PlayerBridge.send("nexttrack");
        else if (ACTION_PREV.equals(a)) PlayerBridge.send("previoustrack");

        return START_STICKY;
    }

    @Override
    public void onState(PlayerBridge.State s) {
        boolean trackChanged = !s.title.equals(title) || !s.artist.equals(artist);
        boolean playChanged = s.playing != playing;
        long newDur = s.duration > 0 ? (long) (s.duration * 1000) : -1;
        long newPos = s.position >= 0 ? (long) (s.position * 1000) : -1;

        title = s.title;
        artist = s.artist;
        playing = s.playing;

        if (playing) wakeLock.acquire();
        else if (wakeLock.isHeld()) wakeLock.release();

        if (!s.artUrl.equals(artUrl)) {
            artUrl = s.artUrl;
            art = null;
            loadArt(artUrl);
            trackChanged = true;
        }

        boolean durChanged = newDur != durationMs;
        durationMs = newDur;
        if (trackChanged || durChanged) applyMetadata();

        long expected = posMs < 0 ? -1
                : posMs + (playChanged ? 0 : (playing ? SystemClock.elapsedRealtime() - posAt : 0));
        boolean drift = newPos >= 0 && (expected < 0 || Math.abs(newPos - expected) > 1500);
        if (trackChanged || playChanged || drift) {
            posMs = newPos;
            posAt = SystemClock.elapsedRealtime();
            applyPlaybackState();
        }

        if (trackChanged || playChanged) nm.notify(NOTIF_ID, buildNotification());
    }

    private void applyMetadata() {
        MediaMetadata.Builder b = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE,
                        title.isEmpty() ? getString(R.string.app_name) : title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist);
        if (art != null) b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);
        if (durationMs > 0) b.putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs);
        session.setMetadata(b.build());
    }

    private void applyPlaybackState() {
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_SEEK_TO;
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        posMs >= 0 ? posMs : PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                        playing ? 1f : 0f)
                .build());
    }

    private Notification buildNotification() {
        Notification.Action prev = action(R.drawable.ic_prev, "Назад", ACTION_PREV, 1);
        Notification.Action toggle = playing
                ? action(R.drawable.ic_pause, "Пауза", ACTION_PAUSE, 2)
                : action(R.drawable.ic_play, "Играть", ACTION_PLAY, 3);
        Notification.Action next = action(R.drawable.ic_next, "Вперёд", ACTION_NEXT, 4);

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_note)
                .setContentTitle(title.isEmpty() ? getString(R.string.app_name) : title)
                .setContentText(artist)
                .setContentIntent(openAppIntent())
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setShowWhen(false)
                .setOngoing(true)
                .addAction(prev)
                .addAction(toggle)
                .addAction(next)
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));
        if (art != null) b.setLargeIcon(art);
        return b.build();
    }

    private Notification.Action action(int icon, String label, String act, int req) {
        PendingIntent pi = PendingIntent.getService(this, req,
                new Intent(this, KeepAliveService.class).setAction(act),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Action.Builder(Icon.createWithResource(this, icon), label, pi).build();
    }

    private PendingIntent openAppIntent() {
        return PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
    }

    private void loadArt(String url) {
        if (url == null || !url.startsWith("https://")) return;
        io.execute(() -> {
            Bitmap bmp = null;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                try (InputStream in = c.getInputStream()) {
                    bmp = BitmapFactory.decodeStream(in);
                }
                c.disconnect();
                if (bmp != null && (bmp.getWidth() > 512 || bmp.getHeight() > 512)) {
                    bmp = Bitmap.createScaledBitmap(bmp, 512, 512, true);
                }
            } catch (Exception ignored) {
            }
            final Bitmap result = bmp;
            main.post(() -> {
                if (result != null && url.equals(artUrl)) {
                    art = result;
                    applyMetadata();
                    nm.notify(NOTIF_ID, buildNotification());
                }
            });
        });
    }

    @Override
    public void onDestroy() {
        PlayerBridge.setListener(null);
        io.shutdownNow();
        session.setActive(false);
        session.release();
        if (wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}

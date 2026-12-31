package com.nihao.ai;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.net.Uri;
import android.content.pm.ServiceInfo;
import java.util.HashMap;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * AI 播放音乐：前台服务 + MediaPlayer + MediaSession + 通知栏控制。
 * 静态入口供主界面调用；状态变化回调监听者刷新底部播放卡片。
 * 播放失败自动切下一首（连续失败封顶，避免死循环）。
 */
public class MusicService extends Service {
    public interface Listener { void onMusicChanged(); }

    private static MusicService instance;
    private static Listener listener;
    private static final List<JSONObject> queue = new ArrayList<>();
    private static int index = -1;
    private static boolean playing = false;
    private static boolean loading = false;
    private static int failStreak = 0;
    private static String lastError = "";
    private static int generation = 0;
    private boolean prepared = false;
    private Runnable prepareTimeout;

    private MediaPlayer player;
    private MediaSession session;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private Bitmap coverBitmap;
    private final Handler ui = new Handler(Looper.getMainLooper());

    public static void setListener(Listener l) { listener = l; }
    public static boolean hasQueue() { return !queue.isEmpty() && index >= 0; }
    public static boolean isPlaying() { return playing; }
    public static boolean isLoading() { return loading; }
    public static String lastError() { return lastError; }
    public static JSONObject current() {
        return (index >= 0 && index < queue.size()) ? queue.get(index) : null;
    }
    public static int positionMs() {
        try {
            return (instance != null && instance.player != null)
                    ? instance.player.getCurrentPosition() : 0;
        } catch (Exception e) { return 0; }
    }
    public static int durationMs() {
        try {
            if (instance != null && instance.player != null) {
                int d = instance.player.getDuration();
                if (d > 0) return d;
            }
        } catch (Exception ignored) {}
        JSONObject c = current();
        return c == null ? 0 : c.optInt("duration", 0) * 1000;
    }

    private static void notifyChanged() {
        Listener l = listener;
        if (l != null) new Handler(Looper.getMainLooper()).post(l::onMusicChanged);
    }

    public static void playList(Context ctx, JSONArray songs) {
        queue.clear();
        for (int i = 0; i < songs.length(); i++) {
            JSONObject s = songs.optJSONObject(i);
            if (s != null && !s.optString("url", "").isEmpty()) queue.add(s);
        }
        if (queue.isEmpty()) return;
        index = 0;
        failStreak = 0;
        lastError = "";
        Intent i = new Intent(ctx, MusicService.class).setAction("play");
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
        notifyChanged();
    }

    public static void toggle(Context ctx) {
        if (!hasQueue()) return;
        if (instance != null) instance.ui.post(instance::toggleInternal);
        else ctx.startService(new Intent(ctx, MusicService.class).setAction("toggle"));
    }
    public static void next(Context ctx) {
        if (!hasQueue()) return;
        if (instance != null) instance.ui.post(() -> instance.playNext(true));
        else ctx.startService(new Intent(ctx, MusicService.class).setAction("next"));
    }
    public static void stopAll(Context ctx) {
        if (instance != null) instance.ui.post(instance::stopPlayback);
        else {
            queue.clear(); index = -1; playing = false; loading = false; notifyChanged();
            try { ctx.startService(new Intent(ctx, MusicService.class).setAction("stop")); }
            catch (Exception ignored) {}
        }
    }
    private void toggleInternal() {
        if (loading) { // 加载卡住时点播放=取消加载，停在当前首，再点重新播
            generation++;
            cancelPrepareTimeout();
            releasePlayer();
            prepared = false; loading = false; playing = false;
            lastError = "";
            updateNotification(); notifyChanged();
        } else if (playing) pause();
        else resume();
    }
    private void cancelPrepareTimeout() {
        if (prepareTimeout != null) { ui.removeCallbacks(prepareTimeout); prepareTimeout = null; }
    }
    public static void seekTo(int ms) {
        if (instance != null && instance.player != null) {
            try { instance.player.seekTo(Math.max(0, ms)); } catch (Exception ignored) {}
            instance.updateSessionState();
            notifyChanged();
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        session = new MediaSession(this, "nihao-music");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { resume(); }
            @Override public void onPause() { pause(); }
            @Override public void onSkipToNext() { playNext(true); }
            @Override public void onStop() { stopPlayback(); }
            @Override public void onSeekTo(long pos) { seekTo((int) pos); }
        });
        session.setActive(true);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    "music", "音乐播放", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? "" : String.valueOf(intent.getAction());
        // 前台服务必须尽快 startForeground，否则系统杀进程
        try {
            if (Build.VERSION.SDK_INT >= 29)
                startForeground(42, buildNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(42, buildNotification());
        } catch (Exception ignored) {}
        switch (action) {
            case "play" -> playCurrent();
            case "toggle" -> toggleInternal();
            case "next" -> playNext(true);
            case "stop" -> stopPlayback();
            default -> { }
        }
        return START_STICKY;
    }

    private void requestFocus() {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setOnAudioFocusChangeListener(change -> {
                            if (change == AudioManager.AUDIOFOCUS_LOSS
                                    || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) pause();
                        }).build();
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception ignored) {}
    }

    private void playCurrent() {
        JSONObject song = current();
        if (song == null) return;
        releasePlayer();
        cancelPrepareTimeout();
        prepared = false;
        final int gen = ++generation;
        loading = true;
        playing = false;
        notifyChanged();
        updateNotification();
        requestFocus();
        player = new MediaPlayer();
        try {
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
            Map<String, String> headers = new HashMap<>();
            headers.put("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
            String ref = song.optString("referer", "");
            headers.put("Referer", ref.isEmpty() ? "https://www.kuwo.cn/" : ref);
            player.setDataSource(this, Uri.parse(song.optString("url", "")), headers);
            player.setOnPreparedListener(mp -> {
                if (gen != generation) return;
                cancelPrepareTimeout();
                prepared = true;
                loading = false;
                playing = true;
                failStreak = 0;
                mp.start();
                updateSessionState();
                updateNotification();
                notifyChanged();
            });
            player.setOnCompletionListener(mp -> { if (gen == generation) playNext(false); });
            player.setOnErrorListener((mp, what, extra) -> {
                if (gen != generation) return true;
                cancelPrepareTimeout();
                prepared = false;
                loading = false;
                playing = false;
                lastError = "这首播放失败，已切下一首";
                failStreak++;
                if (failStreak < Math.min(queue.size(), 5)) {
                    playNext(false);
                } else {
                    lastError = "这批歌曲都播放失败，换个歌名试试";
                    updateNotification();
                    notifyChanged();
                }
                return true;
            });
            player.setOnInfoListener((mp, what, extra) -> {
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) { loading = true; notifyChanged(); }
                else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) { loading = false; notifyChanged(); }
                return false;
            });
            player.prepareAsync();
            // prepare 超时兜底：12 秒没准备好就切下一首，绝不无限卡住
            prepareTimeout = () -> {
                if (gen != generation || prepared) return;
                generation++;
                releasePlayer();
                loading = false; playing = false;
                lastError = "这首加载超时，已切下一首";
                failStreak++;
                if (failStreak < Math.min(queue.size(), 5)) playNext(false);
                else { lastError = "这批歌曲都播放失败，换个歌名试试"; updateNotification(); notifyChanged(); }
            };
            ui.postDelayed(prepareTimeout, 12000);
            loadCover(song.optString("cover", ""));
        } catch (Exception e) {
            loading = false;
            failStreak++;
            if (failStreak < Math.min(queue.size(), 5)) playNext(false);
            else { lastError = "播放失败，换个歌名试试"; notifyChanged(); }
        }
    }

    private void playNext(boolean manual) {
        if (queue.isEmpty()) return;
        if (manual) failStreak = 0;
        index = (index + 1) % queue.size();
        playCurrent();
    }

    private void pause() {
        try {
            if (player != null && playing) player.pause();
        } catch (Exception ignored) {}
        playing = false;
        updateSessionState();
        updateNotification();
        notifyChanged();
    }

    private void resume() {
        if (player == null || !prepared) { playCurrent(); return; }
        try {
            requestFocus();
            player.start();
            playing = true;
        } catch (Exception e) {
            playCurrent();
            return;
        }
        updateSessionState();
        updateNotification();
        notifyChanged();
    }

    private void stopPlayback() {
        generation++;
        cancelPrepareTimeout();
        prepared = false;
        playing = false;
        loading = false;
        releasePlayer();
        queue.clear();
        index = -1;
        try { stopForeground(true); } catch (Exception ignored) {}
        notifyChanged();
        stopSelf();
    }

    private void releasePlayer() {
        if (player != null) {
            try { player.reset(); } catch (Exception ignored) {}
            try { player.release(); } catch (Exception ignored) {}
            player = null;
        }
    }

    private void loadCover(String url) {
        coverBitmap = null;
        if (url == null || url.isEmpty()) return;
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                c.setRequestProperty("User-Agent", "Mozilla/5.0");
                try (InputStream in = c.getInputStream()) {
                    Bitmap b = BitmapFactory.decodeStream(in);
                    if (b != null) {
                        coverBitmap = b;
                        ui.post(() -> { updateSessionState(); updateNotification(); notifyChanged(); });
                    }
                }
            } catch (Exception ignored) {}
        }, "music-cover").start();
    }

    public static Bitmap cover() { return instance == null ? null : instance.coverBitmap; }

    private void updateSessionState() {
        if (session == null) return;
        JSONObject song = current();
        if (song != null) {
            MediaMetadata.Builder mb = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, song.optString("title", ""))
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, song.optString("artist", ""))
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs());
            if (coverBitmap != null) mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, coverBitmap);
            session.setMetadata(mb.build());
        }
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_STOP
                | PlaybackState.ACTION_SEEK_TO;
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(playing ? PlaybackState.STATE_PLAYING
                                : loading ? PlaybackState.STATE_BUFFERING
                                : PlaybackState.STATE_PAUSED,
                        positionMs(), playing ? 1f : 0f)
                .build());
    }

    private PendingIntent actionIntent(String action, int code) {
        Intent i = new Intent(this, MusicService.class).setAction(action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        return PendingIntent.getService(this, code, i, flags);
    }

    private Notification buildNotification() {
        JSONObject song = current();
        String title = song == null ? "妳好AI 音乐" : song.optString("title", "妳好AI 音乐");
        String artist = song == null ? "" : song.optString("artist", "");
        Intent open = new Intent(this, A.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent content = PendingIntent.getActivity(this, 0, open, flags);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, "music")
                : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(title)
                .setContentText(artist.isEmpty() ? "妳好AI 正在播放" : artist)
                .setContentIntent(content)
                .setOngoing(playing)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(new Notification.Action.Builder(
                        playing ? android.R.drawable.ic_media_pause
                                : android.R.drawable.ic_media_play,
                        playing ? "暂停" : "播放", actionIntent("toggle", 1)).build())
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_next, "下一首",
                        actionIntent("next", 2)).build())
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel, "停止",
                        actionIntent("stop", 3)).build());
        if (coverBitmap != null) b.setLargeIcon(coverBitmap);
        if (session != null) {
            b.setStyle(new Notification.MediaStyle()
                    .setMediaSession(session.getSessionToken())
                    .setShowActionsInCompactView(0, 1));
        }
        return b.build();
    }

    private void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && hasQueue()) nm.notify(42, buildNotification());
        } catch (Exception ignored) {}
        updateSessionState();
    }

    @Override public void onDestroy() {
        releasePlayer();
        if (session != null) { session.setActive(false); session.release(); }
        if (instance == this) instance = null;
        playing = false;
        loading = false;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}

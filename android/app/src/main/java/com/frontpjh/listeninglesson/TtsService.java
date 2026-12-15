package com.frontpjh.listeninglesson;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/**
 * 레슨을 소리로 읽어 주는 포그라운드 서비스.
 * 화면이 꺼져도 계속 읽고, 이어폰·차량 블루투스의 재생/다음/이전 버튼을 받습니다.
 *
 * 재생 목록(playlist)은 화면(WebView)이 만들어서 넘겨주고,
 * 이 서비스는 "줄(line) 단위로 읽기 → 레슨 끝나면 3초 카운트다운 → 다음 레슨"만 책임집니다.
 */
public class TtsService extends Service implements TextToSpeech.OnInitListener {

    public interface Listener {
        void onEvent(String json);
    }

    static volatile Listener listener;
    static volatile TtsService instance;
    static String pendingPlay; // 서비스가 뜨기 전에 들어온 재생 요청

    static final String PREFS = "listening_lesson";
    static final String ACTION_TOGGLE = "com.frontpjh.listeninglesson.TOGGLE";
    static final String ACTION_NEXT = "com.frontpjh.listeninglesson.NEXT";
    static final String ACTION_PREV = "com.frontpjh.listeninglesson.PREV";
    static final String ACTION_STOP = "com.frontpjh.listeninglesson.STOP";

    private static final String CHANNEL_ID = "lesson_playback";
    private static final int NOTI_ID = 1001;
    private static final int COUNTDOWN_SECONDS = 3;

    private final Handler main = new Handler(Looper.getMainLooper());
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private Runnable afterReady;

    private MediaSession session;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean resumeOnFocusGain = false;
    private PowerManager.WakeLock wakeLock;
    private boolean inForeground = false;

    private JSONArray lessons = new JSONArray();
    private int lessonIdx = 0;
    private int lineIdx = 0;
    private String state = "idle"; // idle | playing | paused | countdown
    private int countdownLeft = 0;
    private float rate = 1.0f;
    private boolean autoNext = true;
    private int gen = 0; // 오래된 콜백 무시용 세대 번호

    private final Runnable countdownTick = new Runnable() {
        @Override
        public void run() {
            if (!"countdown".equals(state)) return;
            countdownLeft--;
            if (countdownLeft > 0) {
                emitCountdown();
                main.postDelayed(this, 1000);
            } else {
                state = "playing";
                emitLesson();
                speakCurrent();
            }
        }
    };

    // ---------------------------------------------------------------- 생명주기

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ListeningLesson:tts");
        wakeLock.setReferenceCounted(false);

        createChannel();

        session = new MediaSession(this, "ListeningLesson");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { resumePlayback(); }
            @Override public void onPause() { pausePlayback(); }
            @Override public void onStop() { stopPlayback(); }
            @Override public void onSkipToNext() { nextSection(); }
            @Override public void onSkipToPrevious() { prevSection(); }
        });

        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(change -> main.post(() -> onFocusChange(change)))
                .build();

        tts = new TextToSpeech(this, this);

        if (pendingPlay != null) {
            String p = pendingPlay;
            pendingPlay = null;
            play(p);
        }
    }

    @Override
    public void onInit(int status) {
        if (status != TextToSpeech.SUCCESS) {
            emitError("휴대폰의 음성 읽기(TTS) 엔진을 시작하지 못했어요. 설정 > 접근성 > 텍스트 음성 변환을 확인해 주세요.");
            return;
        }
        int r = tts.setLanguage(Locale.KOREAN);
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            emitError("한국어 음성 데이터가 없어요. 설정 > 텍스트 음성 변환에서 한국어 음성을 내려받아 주세요.");
        }
        tts.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build());
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String utteranceId) { }
            @Override public void onDone(String utteranceId) { main.post(() -> onUtteranceDone(utteranceId)); }
            @Override public void onError(String utteranceId) { main.post(() -> onUtteranceDone(utteranceId)); }
        });
        ttsReady = true;
        if (afterReady != null) {
            Runnable r2 = afterReady;
            afterReady = null;
            r2.run();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_TOGGLE.equals(action)) {
            if ("playing".equals(state) || "countdown".equals(state)) pausePlayback(); else resumePlayback();
        } else if (ACTION_NEXT.equals(action)) {
            nextSection();
        } else if (ACTION_PREV.equals(action)) {
            prevSection();
        } else if (ACTION_STOP.equals(action)) {
            stopPlayback();
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(countdownTick);
        if (tts != null) {
            tts.stop();
            tts.shutdown();
        }
        if (session != null) session.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (audioManager != null && focusRequest != null) audioManager.abandonAudioFocusRequest(focusRequest);
        instance = null;
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 외부에서 부르는 명령

    /** json: {"lessons":[{key,title,lines:[{t,s,h}|{p,s,h}]}], "index":0, "line":0, "autoNext":true} */
    public void play(String json) {
        try {
            JSONObject o = new JSONObject(json);
            lessons = o.optJSONArray("lessons");
            if (lessons == null) lessons = new JSONArray();
            lessonIdx = Math.max(0, o.optInt("index", 0));
            lineIdx = Math.max(0, o.optInt("line", 0));
            autoNext = o.optBoolean("autoNext", true);
        } catch (JSONException e) {
            emitError("재생 목록을 읽지 못했어요.");
            return;
        }
        if (lessons.length() == 0) {
            emitError("재생할 레슨이 없어요.");
            return;
        }
        startPlayback();
    }

    public void pausePlayback() {
        if ("countdown".equals(state)) {
            main.removeCallbacks(countdownTick);
            state = "paused"; // lessonIdx는 이미 다음 레슨을 가리킴
            emitState();
            updateSessionAndNotification();
            return;
        }
        if (!"playing".equals(state)) return;
        gen++;
        tts.stop();
        state = "paused";
        savePos();
        if (wakeLock.isHeld()) wakeLock.release();
        emitState();
        updateSessionAndNotification();
    }

    public void resumePlayback() {
        if (lessons.length() == 0) {
            emit("{\"type\":\"needPlaylist\"}");
            return;
        }
        if ("countdown".equals(state)) { // 카운트다운 중 재생 → 바로 다음 레슨 시작
            main.removeCallbacks(countdownTick);
        }
        startPlayback();
    }

    public void stopPlayback() {
        gen++;
        main.removeCallbacks(countdownTick);
        if (tts != null) tts.stop();
        state = "idle";
        savePos();
        if (wakeLock.isHeld()) wakeLock.release();
        audioManager.abandonAudioFocusRequest(focusRequest);
        session.setActive(false);
        if (inForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            inForeground = false;
        }
        emitState();
    }

    public void setRate(float r) {
        rate = Math.max(0.5f, Math.min(2.0f, r));
        if (tts != null) tts.setSpeechRate(rate);
        if ("playing".equals(state)) speakCurrent(); // 지금 줄부터 새 속도로
    }

    public void setAutoNext(boolean v) {
        autoNext = v;
    }

    public void nextSection() {
        JSONArray lines = currentLines();
        if (lines == null) return;
        int cur = sectionOf(lines, lineIdx);
        int target = -1;
        for (int i = lineIdx + 1; i < lines.length(); i++) {
            if (sectionOf(lines, i) > cur) { target = i; break; }
        }
        if (target < 0) { // 마지막 섹션이면 다음 레슨으로 (들음 표시는 하지 않음)
            if (lessonIdx + 1 < lessons.length()) {
                lessonIdx++;
                lineIdx = 0;
                emitLesson();
            } else {
                return;
            }
        } else {
            lineIdx = target;
        }
        afterJump();
    }

    public void prevSection() {
        JSONArray lines = currentLines();
        if (lines == null) return;
        int cur = sectionOf(lines, lineIdx);
        int start = lineIdx;
        while (start > 0 && sectionOf(lines, start - 1) == cur) start--;
        if (lineIdx - start > 1) {
            lineIdx = start; // 지금 섹션 처음으로
        } else if (start > 0) {
            int prev = sectionOf(lines, start - 1);
            int p = start - 1;
            while (p > 0 && sectionOf(lines, p - 1) == prev) p--;
            lineIdx = p; // 이전 섹션 처음으로
        } else {
            lineIdx = 0;
        }
        afterJump();
    }

    String stateJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "state");
            o.put("state", state);
            o.put("key", currentKey());
            o.put("line", lineIdx);
            o.put("countdown", countdownLeft);
            o.put("rate", (double) rate);
        } catch (JSONException ignored) { }
        return o.toString();
    }

    // ---------------------------------------------------------------- 내부 동작

    private void startPlayback() {
        if (!ttsReady) {
            afterReady = this::startPlayback;
            return;
        }
        audioManager.requestAudioFocus(focusRequest);
        wakeLock.acquire(4 * 60 * 60 * 1000L);
        session.setActive(true);
        state = "playing";
        goForeground();
        emitLesson();
        speakCurrent();
    }

    private void afterJump() {
        savePos();
        if ("playing".equals(state)) {
            speakCurrent();
        } else {
            emitLine();
            updateSessionAndNotification();
        }
    }

    private void speakCurrent() {
        gen++;
        int g = gen;
        JSONArray lines = currentLines();
        if (lines == null) { stopPlayback(); return; }
        if (lineIdx >= lines.length()) { lessonFinished(); return; }
        JSONObject ln = lines.optJSONObject(lineIdx);
        String id = g + ":" + lineIdx;
        savePos();
        emitLine();
        updateSessionAndNotification();
        if (ln != null && ln.has("p")) {
            tts.playSilentUtterance(ln.optLong("p", 1500L), TextToSpeech.QUEUE_FLUSH, id);
        } else {
            String text = ln != null ? ln.optString("t", "") : "";
            if (text.trim().isEmpty()) text = " ";
            tts.setSpeechRate(rate);
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id);
        }
    }

    private void onUtteranceDone(String id) {
        if (id == null) return;
        int colon = id.indexOf(':');
        if (colon < 0) return;
        int g;
        try { g = Integer.parseInt(id.substring(0, colon)); } catch (NumberFormatException e) { return; }
        if (g != gen || !"playing".equals(state)) return;
        lineIdx++;
        speakCurrent();
    }

    private void lessonFinished() {
        String key = currentKey();
        markHeard(this, key);
        emit("{\"type\":\"done\",\"key\":" + JSONObject.quote(key) + "}");
        if (autoNext && lessonIdx + 1 < lessons.length()) {
            lessonIdx++;
            lineIdx = 0;
            state = "countdown";
            countdownLeft = COUNTDOWN_SECONDS;
            emitCountdown();
            updateSessionAndNotification();
            main.postDelayed(countdownTick, 1000);
        } else {
            state = "idle";
            emit("{\"type\":\"end\"}");
            if (wakeLock.isHeld()) wakeLock.release();
            audioManager.abandonAudioFocusRequest(focusRequest);
            updateSessionAndNotification();
            emitState();
        }
    }

    private void onFocusChange(int change) {
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            resumeOnFocusGain = false;
            pausePlayback();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            // 내비게이션 안내·전화 등 → 잠깐 멈췄다가 끝나면 다시 재생
            resumeOnFocusGain = "playing".equals(state);
            pausePlayback();
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            if (resumeOnFocusGain) {
                resumeOnFocusGain = false;
                resumePlayback();
            }
        }
    }

    private JSONArray currentLines() {
        JSONObject l = lessons.optJSONObject(lessonIdx);
        return l == null ? null : l.optJSONArray("lines");
    }

    private String currentKey() {
        JSONObject l = lessons.optJSONObject(lessonIdx);
        return l == null ? "" : l.optString("key", "");
    }

    private String currentTitle() {
        JSONObject l = lessons.optJSONObject(lessonIdx);
        return l == null ? "출퇴근 레슨" : l.optString("title", "출퇴근 레슨");
    }

    private String currentHeading() {
        JSONArray lines = currentLines();
        if (lines == null) return "";
        JSONObject ln = lines.optJSONObject(Math.min(lineIdx, Math.max(0, lines.length() - 1)));
        return ln == null ? "" : ln.optString("h", "");
    }

    private static int sectionOf(JSONArray lines, int i) {
        JSONObject o = lines.optJSONObject(i);
        return o == null ? 0 : o.optInt("s", 0);
    }

    // ---------------------------------------------------------------- 알림·미디어 세션

    private void createChannel() {
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "레슨 재생", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("레슨을 읽어 주는 동안 표시돼요");
        ch.setShowBadge(false);
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(ch);
    }

    private PendingIntent actionIntent(String action, int req) {
        Intent i = new Intent(this, TtsService.class).setAction(action);
        return PendingIntent.getService(this, req, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification buildNotification() {
        boolean playing = "playing".equals(state) || "countdown".equals(state);
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        String text = "countdown".equals(state)
                ? countdownLeft + "초 후 다음 레슨"
                : currentHeading();

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(currentTitle())
                .setContentText(text)
                .setContentIntent(content)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(playing)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, android.R.drawable.ic_media_previous), "이전 섹션",
                        actionIntent(ACTION_PREV, 1)).build())
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play),
                        playing ? "일시정지" : "재생", actionIntent(ACTION_TOGGLE, 2)).build())
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, android.R.drawable.ic_media_next), "다음 섹션",
                        actionIntent(ACTION_NEXT, 3)).build())
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));
        return b.build();
    }

    private void goForeground() {
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTI_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTI_ID, n);
        }
        inForeground = true;
    }

    private void updateSessionAndNotification() {
        int ps;
        if ("playing".equals(state) || "countdown".equals(state)) ps = PlaybackState.STATE_PLAYING;
        else if ("paused".equals(state)) ps = PlaybackState.STATE_PAUSED;
        else ps = PlaybackState.STATE_STOPPED;
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_STOP)
                .setState(ps, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f)
                .build());
        session.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, currentTitle())
                .putString(MediaMetadata.METADATA_KEY_ARTIST, currentHeading())
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "출퇴근 레슨")
                .build());
        if (inForeground) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NOTI_ID, buildNotification());
        }
    }

    // ---------------------------------------------------------------- 저장소 (들음 기록·위치)

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String getHeard(Context c) {
        return prefs(c).getString("heard", "[]");
    }

    static void setHeard(Context c, String json) {
        prefs(c).edit().putString("heard", json).apply();
    }

    static void markHeard(Context c, String key) {
        if (key == null || key.isEmpty()) return;
        try {
            JSONArray a = new JSONArray(getHeard(c));
            for (int i = 0; i < a.length(); i++) if (key.equals(a.optString(i))) return;
            a.put(key);
            setHeard(c, a.toString());
        } catch (JSONException e) {
            setHeard(c, "[" + JSONObject.quote(key) + "]");
        }
    }

    private void savePos() {
        try {
            JSONObject o = new JSONObject();
            o.put("key", currentKey());
            o.put("line", lineIdx);
            prefs(this).edit().putString("pos", o.toString()).apply();
        } catch (JSONException ignored) { }
    }

    // ---------------------------------------------------------------- 화면으로 이벤트 보내기

    private void emit(String json) {
        Listener l = listener;
        if (l != null) l.onEvent(json);
    }

    private void emitState() { emit(stateJson()); }

    private void emitLesson() {
        emit("{\"type\":\"lesson\",\"key\":" + JSONObject.quote(currentKey()) + ",\"line\":" + lineIdx + "}");
        emitState();
    }

    private void emitLine() {
        emit("{\"type\":\"line\",\"key\":" + JSONObject.quote(currentKey()) + ",\"line\":" + lineIdx + "}");
    }

    private void emitCountdown() {
        emit("{\"type\":\"countdown\",\"left\":" + countdownLeft + ",\"key\":" + JSONObject.quote(currentKey()) + "}");
        emitState();
    }

    private void emitError(String msg) {
        emit("{\"type\":\"error\",\"message\":" + JSONObject.quote(msg) + "}");
    }
}

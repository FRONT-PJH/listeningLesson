package com.frontpjh.listeninglesson;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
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
import android.speech.tts.Voice;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 레슨을 소리로 읽어 주는 포그라운드 서비스.
 * 화면이 꺼져도 계속 읽고, 이어폰·차량 블루투스의 재생/다음/이전 버튼을 받습니다.
 *
 * 재생 목록(playlist)은 화면(WebView)이 만들어서 넘겨주고,
 * 이 서비스는 "줄(line) 단위로 읽기 → 레슨 끝나면 3초 카운트다운 → 다음 레슨"만 책임집니다.
 */
public class TtsService extends Service {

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
    private static final String SAMPLE_TEXT = "안녕하세요, 출퇴근 레슨입니다. 오늘도 귀로 쉽고 재밌게 공부해 볼까요?";
    private static final String SAMPLE_ID = "sample";

    private final Handler main = new Handler(Looper.getMainLooper());
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private Runnable afterReady;
    private String enginePkg;               // 사용자가 고른 TTS 엔진 (null = 휴대폰 기본 엔진)
    private volatile String voicesJson = "{\"ready\":false}"; // 화면에 보여 줄 엔진·목소리 목록
    private boolean initFailed = false;     // 기본 엔진까지 시작하지 못함
    private boolean networkFallback = false; // 인터넷 목소리가 실패해 기기 내장 목소리로 잠시 바꿨는지
    private int fallbackRetryGen = -1;       // 내장 목소리로 같은 줄을 다시 읽는 발화의 세대 번호
    private String stuckKey = null;          // 대체 목소리로도 읽지 못해 멈춘 레슨
    private int stuckLine = -1;              // 그 줄 (정상으로 다 읽으면 해제)
    private boolean destroyed = false;
    private String connectedEngine = "";    // 실제로 연결한 엔진 패키지(기본 엔진이면 그때의 기본값)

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

        String savedEngine = prefs(this).getString("ttsEngine", "");
        enginePkg = savedEngine.isEmpty() ? null : savedEngine;
        if (enginePkg != null && !isEngineInstalled(enginePkg)) {
            // 고른 엔진이 지워졌으면 다른 엔진에 대신 연결되기 전에 저장값을 정리합니다.
            prefs(this).edit().remove("ttsEngine").remove("ttsVoice").apply();
            enginePkg = null;
        }
        createTts(enginePkg);
        String sk = prefs(this).getString("stuckKey", "");
        stuckKey = sk.isEmpty() ? null : sk;
        stuckLine = stuckKey == null ? -1 : prefs(this).getInt("stuckLine", -1);

        if (pendingPlay != null) {
            String p = pendingPlay;
            pendingPlay = null;
            play(p);
        }
    }

    /**
     * TTS 엔진을 (다시) 만듭니다. engine이 null이면 휴대폰 기본 엔진.
     * 초기화 결과는 항상 메인 스레드에서, 지금 쓰는 인스턴스의 것만 처리합니다
     * (엔진을 바꾼 직후 예전 엔진의 늦은 응답이 와도 무시).
     */
    private void createTts(String engine) {
        ttsReady = false;
        initFailed = false;
        networkFallback = false;
        fallbackRetryGen = -1;
        final TextToSpeech[] holder = new TextToSpeech[1];
        TextToSpeech.OnInitListener l = status -> main.post(() -> {
            if (!destroyed && holder[0] != null && holder[0] == tts) onTtsInit(status);
        });
        holder[0] = engine == null ? new TextToSpeech(this, l) : new TextToSpeech(this, l, engine);
        tts = holder[0];
        String d = engine != null ? engine : tts.getDefaultEngine();
        connectedEngine = d == null ? "" : d;
    }

    private void onTtsInit(int status) {
        if (status != TextToSpeech.SUCCESS) {
            if (enginePkg != null) {
                // 고른 엔진이 지워졌거나 시작이 안 되면 기본 엔진으로 되돌립니다.
                prefs(this).edit().remove("ttsEngine").remove("ttsVoice").apply();
                enginePkg = null;
                tts.shutdown();
                createTts(null);
                return;
            }
            initFailed = true;
            voicesJson = "{\"ready\":false,\"failed\":true}";
            emit("{\"type\":\"voices\"}");
            afterReady = null;
            if (!"idle".equals(state)) stopPlayback(); // 위치는 저장된 채로 재생 상태·알림 정리
            emitError("휴대폰의 음성 읽기(TTS) 엔진을 시작하지 못했어요. 설정 > 접근성 > 텍스트 음성 변환을 확인해 주세요.");
            return;
        }
        int r = tts.setLanguage(Locale.KOREAN);
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            emitError("한국어 음성 데이터가 없어요. 설정 > 텍스트 음성 변환에서 한국어 음성을 내려받아 주세요.");
        }
        applyVoice();
        tts.setSpeechRate(rate);
        tts.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build());
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String utteranceId) { }
            @Override public void onDone(String utteranceId) { main.post(() -> onUtteranceDone(utteranceId)); }
            @Override public void onError(String utteranceId) { main.post(() -> onUtteranceError(utteranceId, TextToSpeech.ERROR)); }
            @Override public void onError(String utteranceId, int errorCode) { main.post(() -> onUtteranceError(utteranceId, errorCode)); }
        });
        ttsReady = true;
        refreshVoicesJson();
        emit("{\"type\":\"voices\"}");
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
        destroyed = true;
        afterReady = null;
        ttsReady = false;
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
        afterReady = null; // 엔진 준비를 기다리던 재생·예시는 취소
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
        afterReady = null;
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

    /** 화면의 "목소리 고르기"에 보여 줄 목록(JSON). 메인 스레드에서 만들어 둔 것을 돌려줍니다. */
    String voicesJson() {
        return voicesJson;
    }

    /**
     * 목소리를 바꾸고 기억합니다. 엔진이 다르면 엔진을 새로 띄운 뒤 적용합니다.
     * 읽는 중이면 지금 줄부터 새 목소리로 이어 읽고, 아니면 예시 문장을 들려줍니다.
     */
    public void setVoice(String engine, String voiceName) {
        if (engine == null || engine.isEmpty() || !isEngineInstalled(engine)) return;
        prefs(this).edit()
                .putString("ttsEngine", engine)
                .putString("ttsVoice", voiceName == null ? "" : voiceName)
                .apply();
        if (ttsReady && engine.equals(currentEngine())) {
            enginePkg = engine;
            networkFallback = false;
            fallbackRetryGen = -1;
            applyVoice();
            refreshVoicesJson();
            emit("{\"type\":\"voices\"}");
            continueWithNewVoice();
            return;
        }
        reconnect(engine, true);
    }

    /**
     * 엔진을 새로 연결합니다. 지금 읽던 것은 멈추되 위치·상태는 그대로 두고,
     * 준비되면 재생 중이었으면 이어 읽고, sample이면(사용자가 고른 경우) 예시를 들려줍니다.
     */
    private void reconnect(String engine, boolean sample) {
        gen++;
        if (tts != null) {
            tts.stop();
            tts.shutdown();
        }
        enginePkg = engine;
        voicesJson = "{\"ready\":false}";
        emit("{\"type\":\"voices\"}");
        final boolean wasPlaying = "playing".equals(state);
        if (afterReady == null) { // 시작 대기 중인 재생이 있으면 그대로 둠
            afterReady = () -> {
                if ("playing".equals(state)) speakCurrent();
                else if (sample && !wasPlaying) continueWithNewVoice(); // 바꾸는 사이 일시정지했으면 예시도 생략
            };
        }
        createTts(engine);
    }

    private void retryInit() {
        if (tts != null) tts.shutdown();
        createTts(enginePkg);
    }

    private void continueWithNewVoice() {
        if ("playing".equals(state)) {
            speakCurrent();
        } else {
            tts.setSpeechRate(rate);
            tts.speak(SAMPLE_TEXT, TextToSpeech.QUEUE_FLUSH, null, SAMPLE_ID);
        }
    }

    /** 화면으로 돌아올 때(예: 휴대폰 음성 설정에서 목소리를 내려받고 복귀) 목록을 새로 만듭니다. */
    public void refreshVoices() {
        if (ttsReady) {
            if (enginePkg == null) {
                // 앱에서 엔진을 고른 적이 없고, 휴대폰 기본 엔진이 바뀌었으면 새 기본 엔진으로 다시 연결
                String d = tts.getDefaultEngine();
                if (d != null && !d.isEmpty() && !d.equals(connectedEngine)) {
                    reconnect(null, false);
                    return;
                }
            }
            refreshVoicesJson();
            emit("{\"type\":\"voices\"}");
        } else if (initFailed) {
            retryInit(); // 실패했던 엔진 초기화를 다시 시도 (대기 중인 재생 요청은 그대로 유지)
        }
    }

    private boolean isEngineInstalled(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            Intent i = new Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE);
            for (ResolveInfo ri : getPackageManager().queryIntentServices(i, 0)) {
                if (ri.serviceInfo != null && pkg.equals(ri.serviceInfo.packageName)) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    private String currentEngine() {
        return enginePkg != null ? enginePkg : connectedEngine;
    }

    private List<Voice> koreanVoices() {
        List<Voice> out = new ArrayList<>();
        Set<Voice> all;
        try {
            all = tts.getVoices();
        } catch (Exception e) {
            return out;
        }
        if (all == null) return out;
        for (Voice v : all) {
            if (v == null || v.getLocale() == null) continue;
            if (!"ko".equals(v.getLocale().getLanguage())) continue;
            Set<String> f = v.getFeatures();
            if (f != null && f.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
            out.add(v);
        }
        // 음질 높은 순 → 인터넷 필요 없는 것 먼저 → 이름순
        out.sort((a, b) -> {
            if (a.getQuality() != b.getQuality()) return b.getQuality() - a.getQuality();
            if (a.isNetworkConnectionRequired() != b.isNetworkConnectionRequired())
                return a.isNetworkConnectionRequired() ? 1 : -1;
            return a.getName().compareTo(b.getName());
        });
        return out;
    }

    /**
     * 저장된 목소리가 있으면 그것을, 없으면 이 엔진의 한국어 목소리 중
     * 인터넷 없이 쓸 수 있는 가장 좋은 음질의 목소리를 고릅니다(기본 목소리보다 나을 때만).
     */
    private void applyVoice() {
        List<Voice> ko = koreanVoices();
        if (ko.isEmpty()) return;
        String want = prefs(this).getString("ttsVoice", "");
        if (!want.isEmpty()) {
            for (Voice v : ko) {
                if (want.equals(v.getName())) { tts.setVoice(v); return; }
            }
        }
        Voice best = bestLocal(ko);
        if (best == null) return;
        Voice cur = null;
        try { cur = tts.getVoice(); } catch (Exception ignored) { }
        boolean curIsKo = cur != null && cur.getLocale() != null && "ko".equals(cur.getLocale().getLanguage());
        if (!curIsKo || best.getQuality() > cur.getQuality()) tts.setVoice(best);
    }

    private static Voice bestLocal(List<Voice> ko) {
        for (Voice v : ko) {
            if (!v.isNetworkConnectionRequired()) return v; // 이미 음질 높은 순으로 정렬됨
        }
        return null;
    }

    private void refreshVoicesJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("ready", true);
            o.put("engine", currentEngine());
            JSONArray engines = new JSONArray();
            for (TextToSpeech.EngineInfo e : tts.getEngines()) {
                engines.put(new JSONObject().put("name", e.name).put("label", e.label));
            }
            o.put("engines", engines);
            Voice cur = null;
            try { cur = tts.getVoice(); } catch (Exception ignored) { }
            o.put("voice", cur != null ? cur.getName() : "");
            JSONArray voices = new JSONArray();
            for (Voice v : koreanVoices()) {
                voices.put(new JSONObject()
                        .put("name", v.getName())
                        .put("q", v.getQuality())
                        .put("net", v.isNetworkConnectionRequired()));
            }
            o.put("voices", voices);
        } catch (Exception e) {
            return;
        }
        voicesJson = o.toString();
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
            if (initFailed) retryInit();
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
        int res;
        if (ln != null && ln.has("p")) {
            res = tts.playSilentUtterance(ln.optLong("p", 1500L), TextToSpeech.QUEUE_FLUSH, id);
        } else {
            String text = ln != null ? ln.optString("t", "") : "";
            if (text.trim().isEmpty()) text = " ";
            tts.setSpeechRate(rate);
            res = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id);
        }
        if (res == TextToSpeech.ERROR) {
            // 엔진이 요청을 받지 못함(연결 끊김 등): 콜백이 오지 않으므로 직접 멈추고 알림.
            // 줄을 넘기지 않음(넘기면 빈 소리로 레슨이 끝나 '들음'으로 기록될 수 있음).
            main.post(() -> {
                if (destroyed || g != gen || !"playing".equals(state)) return;
                if (fallbackRetryGen == g) { // 내장 목소리로 다시 읽기도 못 함
                    fallbackRetryGen = -1;
                    setStuck(currentKey(), lineIdx);
                }
                pausePlayback();
                emitError("음성 엔진이 응답하지 않아 멈췄어요. ▶를 다시 누르거나 🗣 목소리 고르기에서 목소리를 바꿔 주세요.");
            });
        }
    }

    /**
     * 읽기 실패. 인터넷이 필요한 목소리가 (터널 등에서) 실패하면 같은 줄을 기기 내장 목소리로
     * 한 번 다시 읽습니다. 바꿀 목소리가 없거나 다시 읽기도 실패하면 그 줄에서 멈춥니다
     * (못 들은 레슨이 "들음"으로 기록되지 않게). 기기 내장 목소리의 실패는 예전처럼 그 줄을 건너뜁니다.
     */
    private void onUtteranceError(String id, int code) {
        if (!destroyed && ttsReady && isCurrentUtterance(id)) {
            boolean retrying = fallbackRetryGen == gen; // 내장 목소리로 다시 읽던 줄이 또 실패
            if (lineIdx == stuckLine && currentKey().equals(stuckKey)) {
                // 이미 한 번 멈췄던 줄을 다시 재생했는데 또 실패: 넘기지 않고 다시 멈춤
                pausePlayback();
                emitError("이 줄을 읽지 못해 다시 멈췄어요. 🗣 목소리 고르기에서 다른 목소리를 고르거나 다음으로 넘겨 주세요.");
                return;
            }
            Voice cur = null;
            try { cur = tts.getVoice(); } catch (Exception ignored) { }
            boolean netErr = code == TextToSpeech.ERROR_NETWORK || code == TextToSpeech.ERROR_NETWORK_TIMEOUT
                    || (cur != null && cur.isNetworkConnectionRequired());
            if (netErr && !retrying && !networkFallback) {
                Voice local = bestLocal(koreanVoices());
                if (local != null && tts.setVoice(local) == TextToSpeech.SUCCESS) {
                    networkFallback = true;
                    refreshVoicesJson(); // 목록에도 실제로 쓰는 목소리를 표시
                    emit("{\"type\":\"voices\"}");
                    speakCurrent(); // 줄 위치 그대로 다시 읽기
                    fallbackRetryGen = gen;
                    return;
                }
            }
            if (netErr || retrying) {
                fallbackRetryGen = -1;
                // 내장 목소리로 다시 읽기까지 실패한 줄만 표시 (내장 목소리가 없어 멈춘 경우는
                // 나중에 목소리를 설치하면 다시 대체할 수 있게 표시하지 않음)
                if (retrying) setStuck(currentKey(), lineIdx);
                pausePlayback(); // 지금 줄에서 멈춤(위치 저장)
                emitError("인터넷이 필요한 목소리를 읽지 못해 멈췄어요. 통신이 되면 ▶를 누르거나, 🗣 목소리 고르기에서 기기 내장 목소리를 골라 주세요.");
                return;
            }
        }
        advanceAfter(id, false);
    }

    private boolean isCurrentUtterance(String id) {
        if (id == null) return false;
        int colon = id.indexOf(':');
        if (colon < 0) return false;
        try {
            return Integer.parseInt(id.substring(0, colon)) == gen && "playing".equals(state);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private void onUtteranceDone(String id) {
        advanceAfter(id, true);
    }

    /** 대체 목소리로도 읽지 못한 줄 표시. 앱을 다시 켜도 유지되도록 저장합니다. */
    private void setStuck(String key, int line) {
        stuckKey = key;
        stuckLine = line;
        if (key == null) prefs(this).edit().remove("stuckKey").remove("stuckLine").apply();
        else prefs(this).edit().putString("stuckKey", key).putInt("stuckLine", line).apply();
    }

    /** 발화가 끝나면(ok=false면 실패했지만 건너뛰는 경우) 다음 줄로 넘어갑니다. */
    private void advanceAfter(String id, boolean ok) {
        if (destroyed) return;
        if (id == null) return;
        int colon = id.indexOf(':');
        if (colon < 0) return;
        int g;
        try { g = Integer.parseInt(id.substring(0, colon)); } catch (NumberFormatException e) { return; }
        if (g == fallbackRetryGen) fallbackRetryGen = -1; // 다시 읽기가 끝남
        if (g != gen || !"playing".equals(state)) return;
        if (ok && lineIdx == stuckLine && currentKey().equals(stuckKey)) {
            setStuck(null, -1); // 멈췄던 줄을 끝까지 읽음
        }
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
        boolean loss = change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT;
        if (loss && !"playing".equals(state) && tts != null && ttsReady) {
            tts.stop(); // 일시정지 중 듣던 예시 문장도 안내 음성과 겹치지 않게 멈춤
        }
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

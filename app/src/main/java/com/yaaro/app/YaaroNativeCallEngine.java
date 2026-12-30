package com.yaaro.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpReceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phase N2-6: native callee — offer/answer + ICE via Firebase REST.
 */
public class YaaroNativeCallEngine {

    private static final String TAG = "YaaroNativeCall";
    private static final String RTDB =
            "https://mychatapp-179f8-default-rtdb.firebaseio.com";
private static final String FIREBASE_API_KEY =
            "AIzaSyDJ-ndJ6FNMq1GcmkPE7oym6Vaq_FC4bgg";
    private static YaaroNativeCallEngine instance;

    private PeerConnectionFactory factory;
    private PeerConnection peerConnection;
    private AudioTrack localAudioTrack;
    private AudioSource audioSource;
    private JavaAudioDeviceModule audioDeviceModule;
    private EglBase eglBase;
    private boolean initialized = false;

    private String activeCallId;
    private String myUid;
    private String callerUid;
    private String idToken;
    private final AtomicBoolean icePollRunning = new AtomicBoolean(false);
    private final Set<String> seenRemoteIce = new HashSet<>();

    public static synchronized YaaroNativeCallEngine get() {
        if (instance == null) instance = new YaaroNativeCallEngine();
        return instance;
    }

    public synchronized void ensureInit(Context context) {
        if (initialized) return;
        Context app = context.getApplicationContext();

        PeerConnectionFactory.InitializationOptions opts =
                PeerConnectionFactory.InitializationOptions.builder(app)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions();
        PeerConnectionFactory.initialize(opts);

        eglBase = EglBase.create();
        audioDeviceModule = JavaAudioDeviceModule.builder(app)
                .setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .createAudioDeviceModule();

        factory = PeerConnectionFactory.builder()
                .setOptions(new PeerConnectionFactory.Options())
                .setAudioDeviceModule(audioDeviceModule)
                .setVideoEncoderFactory(new DefaultVideoEncoderFactory(
                        eglBase.getEglBaseContext(), true, true))
                .setVideoDecoderFactory(new DefaultVideoDecoderFactory(
                        eglBase.getEglBaseContext()))
                .createPeerConnectionFactory();

        initialized = true;
        Log.d(TAG, "Factory ready");
    }

    public void startAsCallee(Context context, String callId) {
        final Context app = context.getApplicationContext();
        new Thread(() -> runCalleeSignaling(app, callId), "yaaro-callee").start();
    }

    private void runCalleeSignaling(Context app, String callId) {
        try {
            SharedPreferences prefs = app.getSharedPreferences("yaaro", Context.MODE_PRIVATE);
            idToken = ensureFreshIdToken(app);
            myUid = prefs.getString("firebase_uid", "");
            if (idToken == null || idToken.isEmpty() || myUid == null || myUid.isEmpty()) {
                Log.e(TAG, "Missing token/uid after refresh");
                return;
            }
 
            ensureInit(app);
            activeCallId = callId;

            AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                am.setSpeakerphoneOn(false);
            }

            // Wait until offer exists (caller may still be publishing)
            JSONObject callData = null;
            for (int i = 0; i < 25; i++) {
                callData = getJson(RTDB + "/calls/" + callId + ".json");
                if (callData != null && callData.has("offer")) break;
                Thread.sleep(800);
            }
            if (callData == null || !callData.has("offer")) {
                Log.e(TAG, "No offer for call " + callId);
                return;
            }

            callerUid = callData.optString("from", "");
            JSONObject offerObj = callData.getJSONObject("offer");
            String offerSdp = offerObj.getString("sdp");
            String offerType = offerObj.optString("type", "offer");
            Log.d(TAG, "Got offer from=" + callerUid);

            MediaConstraints audioConstraints = new MediaConstraints();
            audioSource = factory.createAudioSource(audioConstraints);
            localAudioTrack = factory.createAudioTrack("yaaro_audio", audioSource);
            localAudioTrack.setEnabled(true);

            List<PeerConnection.IceServer> iceServers = new ArrayList<>();
            iceServers.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer());
            iceServers.add(PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer());

            PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(iceServers);
            config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
            config.continualGatheringPolicy =
                    PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;

            peerConnection = factory.createPeerConnection(config, new PeerConnection.Observer() {
                @Override public void onSignalingChange(PeerConnection.SignalingState s) {
                    Log.d(TAG, "signaling=" + s);
                }
                @Override public void onIceConnectionChange(PeerConnection.IceConnectionState s) {
                    Log.d(TAG, "iceConnection=" + s);
                }
                @Override public void onIceConnectionReceivingChange(boolean b) {}
                @Override public void onIceGatheringChange(PeerConnection.IceGatheringState s) {
                    Log.d(TAG, "iceGathering=" + s);
                }
                @Override public void onIceCandidate(IceCandidate c) {
                    if (c == null) return;
                    new Thread(() -> publishIce(c)).start();
                }
                @Override public void onIceCandidatesRemoved(IceCandidate[] c) {}
                @Override public void onAddStream(MediaStream s) {}
                @Override public void onRemoveStream(MediaStream s) {}
                @Override public void onDataChannel(org.webrtc.DataChannel d) {}
                @Override public void onRenegotiationNeeded() {}
                @Override public void onAddTrack(RtpReceiver r, MediaStream[] streams) {
                    if (r != null && r.track() != null) {
                        r.track().setEnabled(true);
                        Log.d(TAG, "remote track kind=" + r.track().kind() + " enabled");
                    }
                }
            });

           if (peerConnection == null) {
                Log.e(TAG, "peerConnection null");
                return;
            }
            peerConnection.addTrack(localAudioTrack);

            // Web offer mein video hota hai — answer mein video m-line hona zaroori
            try {
                peerConnection.addTransceiver(
                        "video",
                        new PeerConnection.RtpTransceiverInit(
                                PeerConnection.RtpTransceiverDirection.RECV_ONLY));
                Log.d(TAG, "video transceiver RECV_ONLY added");
            } catch (Exception te) {
                Log.e(TAG, "video transceiver fail", te);
            }
            
            SessionDescription remoteOffer =
                    new SessionDescription(SessionDescription.Type.fromCanonicalForm(offerType), offerSdp);
            if (!setRemoteDescriptionSync(remoteOffer)) {
                Log.e(TAG, "setRemoteDescription failed");
                return;
            }

            SessionDescription answer = createAnswerSync();
            if (answer == null) {
                Log.e(TAG, "createAnswer failed");
                return;
            }
            if (!setLocalDescriptionSync(answer)) {
                Log.e(TAG, "setLocalDescription failed");
                return;
            }

            JSONObject answerBody = new JSONObject();
            answerBody.put("type", answer.type.canonicalForm());
            answerBody.put("sdp", answer.description);
            int code = putJson(RTDB + "/calls/" + callId + "/answer.json", answerBody.toString());
            Log.d(TAG, "answer published HTTP " + code);
            
Log.d(TAG, "answer published HTTP " + code);

                // Success par hi incoming + pending clear (web fallback safe)
                if (code >= 200 && code < 300) {
                    try {
                        String enc = java.net.URLEncoder.encode(idToken, "UTF-8");
                        String delUrl = RTDB + "/incoming/" + myUid + "/" + callId + ".json?auth=" + enc;
                        HttpURLConnection dc = (HttpURLConnection) new URL(delUrl).openConnection();
                        try {
                            dc.setRequestMethod("DELETE");
                            dc.setConnectTimeout(8000);
                            dc.setReadTimeout(8000);
                            int dcode = dc.getResponseCode();
                            Log.d(TAG, "clearIncoming after answer HTTP " + dcode);
                        } finally {
                            dc.disconnect();
                        }
                        app.getSharedPreferences("yaaro", Context.MODE_PRIVATE)
                                .edit()
                                .remove("pending_accept_call_id")
                                .apply();
                        Log.d(TAG, "pending_accept cleared after answer success");
                    } catch (Exception ce) {
                        Log.e(TAG, "post-answer cleanup fail", ce);
                    }
                }
            
            startIcePolling();
        } catch (Exception e) {
            Log.e(TAG, "runCalleeSignaling fail", e);
        }
    }

    private void publishIce(IceCandidate c) {
        try {
            if (activeCallId == null || myUid == null || idToken == null) return;
            JSONObject body = new JSONObject();
            body.put("candidate", c.sdp);
            body.put("sdpMid", c.sdpMid);
            body.put("sdpMLineIndex", c.sdpMLineIndex);
            // Web uses candidate.toJSON() — also send sdpMid/index style
            String path = RTDB + "/calls/" + activeCallId + "/candidates/" + myUid + ".json";
            int code = postJson(path, body.toString());
            Log.d(TAG, "ICE publish HTTP " + code);
        } catch (Exception e) {
            Log.e(TAG, "publishIce fail", e);
        }
    }

    private void startIcePolling() {
        if (!icePollRunning.compareAndSet(false, true)) return;
        new Thread(() -> {
            try {
                for (int i = 0; i < 90 && icePollRunning.get(); i++) {
                    pollRemoteIce();
                    Thread.sleep(1000);
                }
            } catch (Exception e) {
                Log.e(TAG, "ICE poll end", e);
            } finally {
                icePollRunning.set(false);
            }
        }, "yaaro-ice-poll").start();
    }

    private void pollRemoteIce() {
        try {
            if (callerUid == null || callerUid.isEmpty() || activeCallId == null) return;
            JSONObject all = getJson(
                    RTDB + "/calls/" + activeCallId + "/candidates/" + callerUid + ".json");
            if (all == null) return;
            Iterator<String> keys = all.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (seenRemoteIce.contains(key)) continue;
                seenRemoteIce.add(key);
                JSONObject c = all.optJSONObject(key);
                if (c == null) continue;
                String cand = c.optString("candidate", null);
                if (cand == null || cand.isEmpty()) continue;
                String mid = c.optString("sdpMid", "0");
                int index = c.optInt("sdpMLineIndex", 0);
                IceCandidate ice = new IceCandidate(mid, index, cand);
                if (peerConnection != null) {
                    peerConnection.addIceCandidate(ice);
                    Log.d(TAG, "remote ICE added " + key);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "pollRemoteIce", e);
        }
    }

    private boolean setRemoteDescriptionSync(SessionDescription sdp) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean(false);
        peerConnection.setRemoteDescription(new SdpObserver() {
            @Override public void onCreateSuccess(SessionDescription sessionDescription) {}
            @Override public void onSetSuccess() { ok.set(true); latch.countDown(); }
            @Override public void onCreateFailure(String s) { latch.countDown(); }
            @Override public void onSetFailure(String s) {
                Log.e(TAG, "setRemote fail " + s);
                latch.countDown();
            }
        }, sdp);
        latch.await(15, TimeUnit.SECONDS);
        return ok.get();
    }

    private SessionDescription createAnswerSync() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        final SessionDescription[] out = new SessionDescription[1];
        MediaConstraints constraints = new MediaConstraints();
        peerConnection.createAnswer(new SdpObserver() {
            @Override public void onCreateSuccess(SessionDescription sessionDescription) {
                out[0] = sessionDescription;
                latch.countDown();
            }
            @Override public void onSetSuccess() {}
            @Override public void onCreateFailure(String s) {
                Log.e(TAG, "createAnswer fail " + s);
                latch.countDown();
            }
            @Override public void onSetFailure(String s) { latch.countDown(); }
        }, constraints);
        latch.await(15, TimeUnit.SECONDS);
        return out[0];
    }

    private boolean setLocalDescriptionSync(SessionDescription sdp) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean(false);
        peerConnection.setLocalDescription(new SdpObserver() {
            @Override public void onCreateSuccess(SessionDescription sessionDescription) {}
            @Override public void onSetSuccess() { ok.set(true); latch.countDown(); }
            @Override public void onCreateFailure(String s) { latch.countDown(); }
            @Override public void onSetFailure(String s) {
                Log.e(TAG, "setLocal fail " + s);
                latch.countDown();
            }
        }, sdp);
        latch.await(15, TimeUnit.SECONDS);
        return ok.get();
    }

    private JSONObject getJson(String urlNoAuth) throws Exception {
        String url = urlNoAuth
                + (urlNoAuth.contains("?") ? "&" : "?")
                + "auth=" + URLEncoder.encode(idToken, "UTF-8");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod("GET");
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                Log.e(TAG, "GET " + code + " " + urlNoAuth);
                return null;
            }
            String body = readStream(c.getInputStream());
            if (body == null || body.equals("null") || body.isEmpty()) return null;
            return new JSONObject(body);
        } finally {
            c.disconnect();
        }
    }

    private int putJson(String urlNoAuth, String json) throws Exception {
        String url = urlNoAuth
                + (urlNoAuth.contains("?") ? "&" : "?")
                + "auth=" + URLEncoder.encode(idToken, "UTF-8");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod("PUT");
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            c.getOutputStream().write(bytes);
            return c.getResponseCode();
        } finally {
            c.disconnect();
        }
    }

    private int postJson(String urlNoAuth, String json) throws Exception {
        String url = urlNoAuth
                + (urlNoAuth.contains("?") ? "&" : "?")
                + "auth=" + URLEncoder.encode(idToken, "UTF-8");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            c.getOutputStream().write(bytes);
            return c.getResponseCode();
        } finally {
            c.disconnect();
        }
    }

    private static String readStream(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[2048];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toString("UTF-8");
    }
public static String ensureFreshIdToken(Context context) {
        SharedPreferences prefs =
                context.getSharedPreferences("yaaro", Context.MODE_PRIVATE);
        String idToken = prefs.getString("firebase_id_token", "");
        String refreshToken = prefs.getString("firebase_refresh_token", "");

        if (refreshToken == null || refreshToken.isEmpty()) {
            Log.w(TAG, "No refresh_token — using existing id_token");
            return idToken != null ? idToken : "";
        }

        HttpURLConnection c = null;
        try {
            URL url = new URL(
                    "https://securetoken.googleapis.com/v1/token?key="
                            + FIREBASE_API_KEY);
            c = (HttpURLConnection) url.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            c.setDoOutput(true);
            c.setRequestProperty(
                    "Content-Type", "application/x-www-form-urlencoded");

            String body = "grant_type=refresh_token&refresh_token="
                    + URLEncoder.encode(refreshToken, "UTF-8");
            c.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));

            int code = c.getResponseCode();
            InputStream stream = (code >= 200 && code < 300)
                    ? c.getInputStream()
                    : c.getErrorStream();
            String resp = readStream(stream);

            if (code < 200 || code >= 300) {
                Log.e(TAG, "Token refresh HTTP " + code + " " + resp);
                return idToken != null ? idToken : "";
            }

            JSONObject json = new JSONObject(resp);
            String newId = json.optString("id_token", "");
            String newRefresh = json.optString("refresh_token", refreshToken);

            if (!newId.isEmpty()) {
                prefs.edit()
                        .putString("firebase_id_token", newId)
                        .putString("firebase_refresh_token", newRefresh)
                        .apply();
                Log.d(TAG, "Token refreshed OK");
                return newId;
            }
        } catch (Exception e) {
            Log.e(TAG, "Token refresh fail", e);
        } finally {
            if (c != null) c.disconnect();
        }
        return idToken != null ? idToken : "";
    }
    
    public synchronized void stop() {
        icePollRunning.set(false);
        try {
            if (peerConnection != null) {
                peerConnection.close();
                peerConnection = null;
            }
            if (localAudioTrack != null) {
                localAudioTrack.setEnabled(false);
                localAudioTrack.dispose();
                localAudioTrack = null;
            }
            if (audioSource != null) {
                audioSource.dispose();
                audioSource = null;
            }
        } catch (Exception e) {
            Log.e(TAG, "stop error", e);
        }
        seenRemoteIce.clear();
        activeCallId = null;
        callerUid = null;
        Log.d(TAG, "engine stopped");
    }

    public String getActiveCallId() {
        return activeCallId;
    }
}

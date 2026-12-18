package com.yaaro.app;

import android.content.Context;
import android.media.AudioManager;
import android.util.Log;

import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.MediaConstraints;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.util.ArrayList;
import java.util.List;

/**
 * Phase N2-5: native WebRTC factory + local mic.
 * Offer/Answer/ICE (signaling) = N2-6.
 */
public class YaaroNativeCallEngine {

    private static final String TAG = "YaaroNativeCall";

    private static YaaroNativeCallEngine instance;

    private PeerConnectionFactory factory;
    private PeerConnection peerConnection;
    private AudioTrack localAudioTrack;
    private AudioSource audioSource;
    private JavaAudioDeviceModule audioDeviceModule;
    private EglBase eglBase;
    private boolean initialized = false;
    private String activeCallId;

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

        PeerConnectionFactory.Options pcOptions = new PeerConnectionFactory.Options();
        factory = PeerConnectionFactory.builder()
                .setOptions(pcOptions)
                .setAudioDeviceModule(audioDeviceModule)
                .setVideoEncoderFactory(new DefaultVideoEncoderFactory(
                        eglBase.getEglBaseContext(), true, true))
                .setVideoDecoderFactory(new DefaultVideoDecoderFactory(
                        eglBase.getEglBaseContext()))
                .createPeerConnectionFactory();

        initialized = true;
        Log.d(TAG, "PeerConnectionFactory ready");
    }

    /** Callee Accept — start mic + empty PeerConnection (signaling next step). */
    public synchronized void startAsCallee(Context context, String callId) {
        ensureInit(context);
        activeCallId = callId;

        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            am.setMode(AudioManager.MODE_IN_COMMUNICATION);
            am.setSpeakerphoneOn(false);
        }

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
            @Override public void onIceCandidate(org.webrtc.IceCandidate c) {
                Log.d(TAG, "local ICE (signaling N2-6)");
            }
            @Override public void onIceCandidatesRemoved(org.webrtc.IceCandidate[] c) {}
            @Override public void onAddStream(org.webrtc.MediaStream s) {}
            @Override public void onRemoveStream(org.webrtc.MediaStream s) {}
            @Override public void onDataChannel(org.webrtc.DataChannel d) {}
            @Override public void onRenegotiationNeeded() {}
            @Override public void onAddTrack(org.webrtc.RtpReceiver r, org.webrtc.MediaStream[] s) {
                Log.d(TAG, "remote track (need N2-6 signaling)");
            }
        });

        if (peerConnection != null && localAudioTrack != null) {
            peerConnection.addTrack(localAudioTrack);
        }

        Log.d(TAG, "startAsCallee callId=" + callId + " mic ON");
    }

    public synchronized void stop() {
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
        activeCallId = null;
        Log.d(TAG, "engine stopped");
    }

    public String getActiveCallId() {
        return activeCallId;
    }
}

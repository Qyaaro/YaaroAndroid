package com.yaaro.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.FirebaseDatabase;

import org.webrtc.PeerConnection;

import java.util.Collections;

/**
 * Owns the native WebRTC voice answer after a direct notification action.
 * The Firebase call and signed-in receiver are re-verified before microphone
 * capture. The ongoing notification body is the only route to MainActivity.
 */
public final class NativeCallService extends Service {
    public static final String ACTION_ANSWER = "com.yaaro.app.NATIVE_CALL_ANSWER";
    public static final String ACTION_STOP = "com.yaaro.app.NATIVE_CALL_STOP";
    public static final String EXTRA_CALL_ID = "native_call_id";
    private static final String CHANNEL_ID = "yaaro_native_active_call";
    private static final int NOTIFICATION_ID = 2109;
    private static final String TAG = "YaaroNativeCall";

    private String activeCallId;
    private NativeVoiceCallCoordinator coordinator;
    private NativeAnswerSignalingBridge bridge;
    private boolean foregroundStarted;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        String callId = intent.getStringExtra(EXTRA_CALL_ID);

        if (ACTION_STOP.equals(action)) {
            if (activeCallId != null && activeCallId.equals(callId)) stopNativeCall();
            return START_NOT_STICKY;
        }
        if (!ACTION_ANSWER.equals(action) || callId == null || callId.trim().isEmpty()) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (activeCallId != null) {
            if (activeCallId.equals(callId)) return START_NOT_STICKY;
            Log.w(TAG, "Rejecting second simultaneous native call");
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        activeCallId = callId;
        try {
            startCallForeground("Connecting call…");
        } catch (RuntimeException error) {
            Log.e(TAG, "Microphone foreground service start denied", error);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        verifyAndStartNativeAnswer(callId);
        return START_NOT_STICKY;
    }

    private void startCallForeground(String statusText) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID, "Active voice call", NotificationManager.IMPORTANCE_LOW));
        }

        Intent open = new Intent(this, MainActivity.class);
        open.setAction("com.yaaro.app.ACTION_VIEW_CALL");
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK |
                Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        open.putExtra(YaaroFirebaseMessagingService.EXTRA_FCM_ACTION, "view");
        open.putExtra(YaaroFirebaseMessagingService.EXTRA_CALL_ID, activeCallId);
        PendingIntent pending = PendingIntent.getActivity(this,
                YaaroFirebaseMessagingService.notifyIdFor(activeCallId), open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("QYAARO voice call")
                .setContentText(statusText)
                .setContentIntent(pending)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
        foregroundStarted = true;
    }

    private void updateCallNotification(String statusText) {
        if (!foregroundStarted) return;
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) return;

        Intent open = new Intent(this, MainActivity.class);
        open.setAction("com.yaaro.app.ACTION_VIEW_CALL");
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK |
                Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        open.putExtra(YaaroFirebaseMessagingService.EXTRA_FCM_ACTION, "view");
        open.putExtra(YaaroFirebaseMessagingService.EXTRA_CALL_ID, activeCallId);
        PendingIntent pending = PendingIntent.getActivity(this,
                YaaroFirebaseMessagingService.notifyIdFor(activeCallId), open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("QYAARO voice call")
                .setContentText(statusText)
                .setContentIntent(pending)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setOngoing(true)
                .build();
        manager.notify(NOTIFICATION_ID, notification);
    }

    private void verifyAndStartNativeAnswer(String callId) {
        FirebaseUser receiver = FirebaseAuth.getInstance().getCurrentUser();
        if (receiver == null || !receiver.isEmailVerified()) {
            failCall("Verified native sign-in required");
            return;
        }
        final String receiverUid = receiver.getUid();
        FirebaseDatabase.getInstance().getReference("calls").child(callId)
                .get().addOnCompleteListener(task -> {
                    if (!callId.equals(activeCallId)) return;
                    FirebaseUser current = FirebaseAuth.getInstance().getCurrentUser();
                    if (current == null || !current.isEmailVerified() ||
                            !receiverUid.equals(current.getUid()) ||
                            !task.isSuccessful() || task.getResult() == null) {
                        failCall("Could not verify signed-in receiver and call");
                        return;
                    }

                    DataSnapshot call = task.getResult();
                    String to = call.child("to").getValue(String.class);
                    String from = call.child("from").getValue(String.class);
                    String type = call.child("type").getValue(String.class);
                    String status = call.child("status").getValue(String.class);
                    String offerType = call.child("offer").child("type").getValue(String.class);
                    String offerSdp = call.child("offer").child("sdp").getValue(String.class);

                    if (!receiverUid.equals(to) || from == null || from.trim().isEmpty() ||
                            receiverUid.equals(from) || !"voice".equals(type) ||
                            !"ringing".equals(status) || !"offer".equals(offerType) ||
                            offerSdp == null || offerSdp.trim().isEmpty() ||
                            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                                    != PackageManager.PERMISSION_GRANTED) {
                        failCall("Call is no longer eligible for native answer");
                        return;
                    }
                    startWebRtcAnswer(callId, receiverUid, from);
                });
    }

    private void startWebRtcAnswer(String callId, String receiverUid, String callerUid) {
        try {
            coordinator = new NativeVoiceCallCoordinator();
            if (!coordinator.incoming(callId)) {
                failCall("Native call session could not be created");
                return;
            }

            bridge = new NativeAnswerSignalingBridge(coordinator, callId,
                    receiverUid, callerUid, new NativeAnswerSignalingBridge.Listener() {
                @Override public void onAnswerPublished() {
                    Log.i(TAG, "Native SDP answer published");
                    updateCallNotification("Call accepted · Connecting…");
                }
                @Override public void onConnected() {
                    Log.i(TAG, "Native WebRTC audio connected");
                    updateCallNotification("QYAARO call connected");
                }
                @Override public void onDisconnected() {
                    Log.w(TAG, "Native WebRTC peer disconnected");
                    stopNativeCall();
                }
                @Override public void onEnded(String status) {
                    Log.i(TAG, "Remote call ended: " + status);
                    stopNativeCall();
                }
                @Override public void onFailure(String reason) {
                    Log.e(TAG, "Native answer failed: " + reason);
                    failCall(reason);
                }
            });

            NativePeerConnectionObserver observer = bridge.createObserver();
            PeerConnection.IceServer stun = PeerConnection.IceServer
                    .builder("stun:stun.l.google.com:19302").createIceServer();
            PeerConnection.RTCConfiguration rtcConfig =
                    new PeerConnection.RTCConfiguration(Collections.singletonList(stun));

            coordinator.prepareAnswer(this, callId, rtcConfig, observer);
            bridge.start();
        } catch (RuntimeException | Error error) {
            Log.e(TAG, "Unable to initialize native WebRTC answer", error);
            failCall(error.getMessage() == null ? "Native WebRTC initialization failed" :
                    error.getMessage());
        }
    }

    private void failCall(String reason) {
        Log.e(TAG, "Ending failed native call: " + reason);
        YaaroRingtonePlayer.stop();
        YaaroFirebaseMessagingService.cancelCallNotification(this, activeCallId);
        stopNativeCall();
    }

    private void stopNativeCall() {
        String endingCallId = activeCallId;
        activeCallId = null;
        if (bridge != null) {
            bridge.stop();
            bridge = null;
        }
        if (coordinator != null) {
            coordinator.release();
            coordinator = null;
        }
        if (foregroundStarted) {
            stopForeground(true);
            foregroundStarted = false;
        }
        if (endingCallId != null) {
            YaaroFirebaseMessagingService.cancelCallNotification(this, endingCallId);
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (coordinator != null) coordinator.release();
        coordinator = null;
        bridge = null;
        activeCallId = null;
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}

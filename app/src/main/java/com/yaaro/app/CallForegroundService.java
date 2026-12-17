package com.yaaro.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.core.app.NotificationCompat;

/**
 * Phase N2: keeps process alive during native call.
 * WebRTC media will be added in later steps.
 */
public class CallForegroundService extends Service {

    private static final String TAG = "YaaroCallFGS";
    public static final String CHANNEL_ID = "yaaro_call_service_v1";
    public static final int NOTIF_ID = 45001;

    public static final String EXTRA_CALL_ID = "callId";
    public static final String EXTRA_FROM_NAME = "fromName";
    public static final String EXTRA_ACTION = "call_action"; // accept | ongoing

    public static void startAccept(Context context, String callId, String fromName) {
        Intent i = new Intent(context, CallForegroundService.class);
        i.putExtra(EXTRA_CALL_ID, callId != null ? callId : "");
        i.putExtra(EXTRA_FROM_NAME, fromName != null ? fromName : "Yaaro");
        i.putExtra(EXTRA_ACTION, "accept");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(i);
        } else {
            context.startService(i);
        }
    }

    public static void stop(Context context) {
        context.stopService(new Intent(context, CallForegroundService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String callId = intent != null ? intent.getStringExtra(EXTRA_CALL_ID) : "";
        String fromName = intent != null ? intent.getStringExtra(EXTRA_FROM_NAME) : "Yaaro";
        String action = intent != null ? intent.getStringExtra(EXTRA_ACTION) : "ongoing";
        if (fromName == null || fromName.isEmpty()) fromName = "Yaaro";
        if (callId == null) callId = "";

        Notification notification = buildOngoingNotification(fromName, callId);

        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                        NOTIF_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                                | ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                );
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                        NOTIF_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                );
            } else {
                startForeground(NOTIF_ID, notification);
            }
        } catch (Exception e) {
            Log.e(TAG, "startForeground failed", e);
            startForeground(NOTIF_ID, notification);
        }

        Log.d(TAG, "Service started action=" + action + " callId=" + callId);

        // N2-5/N2-6: native WebRTC accept will start here
        return START_STICKY;
    }

    private Notification buildOngoingNotification(String fromName, String callId) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        open.putExtra(YaaroFirebaseMessagingService.EXTRA_CALL_ID, callId);

        PendingIntent pi = PendingIntent.getActivity(
                this,
                45002,
                open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_call)
                .setContentTitle("Yaaro call")
                .setContentText(fromName + " — ongoing")
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(pi)
                .setSilent(true)
                .build();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "Yaaro ongoing call",
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setDescription("Keeps call alive in background");
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    @Override
    public void onDestroy() {
        Log.d(TAG, "Service stopped");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}

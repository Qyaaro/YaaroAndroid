package com.yaaro.app;
import java.net.HttpURLConnection;
import java.net.URL;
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
import android.content.SharedPreferences;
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

if ("accept".equals(action) && callId != null && !callId.isEmpty()) {
            final String cid = callId;
            final Context appCtx = getApplicationContext();
            new Thread(() -> {
                try {
                    markCallAnswered(cid);
                    clearIncomingForMe(cid);
                    YaaroNativeCallEngine.get().startAsCallee(appCtx, cid);
                    appCtx.getSharedPreferences("yaaro", MODE_PRIVATE)
                            .edit()
                            .remove("pending_accept_call_id")
                            .apply();
                } catch (Exception e) {
                    Log.e(TAG, "accept pipeline fail", e);
                }
            }, "yaaro-accept").start();
        }
        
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

private void markCallAnswered(String callId) {
        try {
            String token = YaaroNativeCallEngine.ensureFreshIdToken(this);
            SharedPreferences prefs = getSharedPreferences("yaaro", MODE_PRIVATE);
            String uid = prefs.getString("firebase_uid", "");
            if (token == null || token.isEmpty()) {
                Log.e(TAG, "No firebase_id_token – cannot mark answered");
                return;
            }

            // Project RTDB URL (yaaro Firebase)
            String base =
                "https://mychatapp-179f8-default-rtdb.firebaseio.com/calls/"
                    + callId;

            // 1) Read current status
            String statusUrl = base + "/status.json?auth=" + token;
            String current = httpGet(statusUrl);
            if (current != null) {
                current = current.replace("\"", "").trim();
            }
            Log.d(TAG, "Current status=" + current);

            if (current != null
                    && !"ringing".equals(current)
                    && !"null".equals(current)
                    && !current.isEmpty()) {
                Log.d(TAG, "Skip answered — status already " + current);
                return;
            }

            // 2) Write answered only when still ringing / empty
            String putUrl = base + "/status.json?auth=" + token;
            int code = httpPut(putUrl, "\"answered\"");
            Log.d(TAG, "mark answered HTTP " + code + " uid=" + uid);
        } catch (Exception e) {
            Log.e(TAG, "markCallAnswered fail", e);
        }
    }
private void clearIncomingForMe(String callId) {
        try {
            String token = YaaroNativeCallEngine.ensureFreshIdToken(this);
            SharedPreferences prefs = getSharedPreferences("yaaro", MODE_PRIVATE);
            String uid = prefs.getString("firebase_uid", "");
            if (token == null || token.isEmpty() || uid == null || uid.isEmpty()) {
                Log.e(TAG, "clearIncoming: missing token/uid");
                return;
            }
            String url = "https://mychatapp-179f8-default-rtdb.firebaseio.com/incoming/"
                    + uid + "/" + callId + ".json?auth=" + token;
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            try {
                c.setRequestMethod("DELETE");
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                int code = c.getResponseCode();
                Log.d(TAG, "clearIncoming HTTP " + code);
            } finally {
                c.disconnect();
            }
        } catch (Exception e) {
            Log.e(TAG, "clearIncoming fail", e);
        }
    }
    
    private static String httpGet(String urlStr) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            c.setRequestMethod("GET");
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                Log.e(TAG, "GET fail " + code);
                return null;
            }
            java.io.InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private static int httpPut(String urlStr, String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            c.setRequestMethod("PUT");
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            c.getOutputStream().write(bytes);
            return c.getResponseCode();
        } finally {
            c.disconnect();
        }
    }
    
    @Override
    public void onDestroy() {
        try {
            YaaroNativeCallEngine.get().stop();
        } catch (Exception ignored) {}
        Log.d(TAG, "Service stopped");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}

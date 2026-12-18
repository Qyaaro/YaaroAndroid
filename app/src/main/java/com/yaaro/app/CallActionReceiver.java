package com.yaaro.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public class CallActionReceiver extends BroadcastReceiver {

    private static final String WORKER_URL =
        "https://yaaro-call-push.aryan3765955.workers.dev/";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;

        String action = intent.getAction();
        String callId = intent.getStringExtra(
            YaaroFirebaseMessagingService.EXTRA_CALL_ID
        );
        if (callId == null || callId.isEmpty()) return;

        final Context app = context.getApplicationContext();
        final PendingResult pending = goAsync();

        YaaroRingtonePlayer.stop();
        YaaroFirebaseMessagingService.cancelCallNotification(app, callId);

        if (YaaroFirebaseMessagingService.ACTION_ACCEPT.equals(action)) {
            // Keep pending id (later native/Web bridge)
            app.getSharedPreferences("yaaro", Context.MODE_PRIVATE)
                .edit()
                .putString("pending_accept_call_id", callId)
                .apply();

            String fromName = intent.getStringExtra(
                YaaroFirebaseMessagingService.EXTRA_FROM_NAME
            );
            if (fromName == null) fromName = "Yaaro";

            // Phase N2: start call service — do NOT open MainActivity UI
            CallForegroundService.startAccept(app, callId, fromName);

            pending.finish();
            return;
        }

        if (!YaaroFirebaseMessagingService.ACTION_DECLINE.equals(action)) {
            pending.finish();
            return;
        }

        // ===== Decline (existing Worker path) =====
        new Thread(() -> {
            try {
                SharedPreferences prefs =
                    app.getSharedPreferences("yaaro", Context.MODE_PRIVATE);
                String token = prefs.getString("firebase_id_token", "");
                String uid = prefs.getString("firebase_uid", "");
                if (token == null || token.isEmpty() ||
                    uid == null || uid.isEmpty()) {
                    Log.e("YaaroDecline", "Missing login session");
                    return;
                }

                JSONObject body = new JSONObject();
                body.put("action", "decline");
                body.put("callId", callId);
                body.put("toUid", uid);

                HttpURLConnection c =
                    (HttpURLConnection) new URL(WORKER_URL).openConnection();
                try {
                    c.setRequestMethod("POST");
                    c.setConnectTimeout(5000);
                    c.setReadTimeout(5000);
                    c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "application/json");
                    c.setRequestProperty("Authorization", "Bearer " + token);

                    byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                    try (OutputStream os = c.getOutputStream()) {
                        os.write(bytes);
                    }
                    int code = c.getResponseCode();
                    Log.d("YaaroDecline", "HTTP " + code);
                } finally {
                    c.disconnect();
                }
            } catch (Exception e) {
                Log.e("YaaroDecline", "fail", e);
            } finally {
                pending.finish();
            }
        }).start();
    }
}

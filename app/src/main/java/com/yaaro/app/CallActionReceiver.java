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
                String token = YaaroNativeCallEngine.ensureFreshIdToken(app);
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
        // Safety: clear incoming even if Worker is slow/fails
                    try {
                        if (token != null && !token.isEmpty() && uid != null && !uid.isEmpty()) {
                            String delUrl =
                                "https://mychatapp-179f8-default-rtdb.firebaseio.com/incoming/"
                                    + uid + "/" + callId + ".json?auth=" + token;
                            HttpURLConnection del =
                                (HttpURLConnection) new URL(delUrl).openConnection();
                            try {
                                del.setRequestMethod("DELETE");
                                del.setConnectTimeout(5000);
                                del.setReadTimeout(5000);
                                int delCode = del.getResponseCode();
                                Log.d("YaaroDecline", "clearIncoming HTTP " + delCode);
                            } finally {
                                del.disconnect();
                            }

                            // status rejected if still ringing
                            String stUrl =
                                "https://mychatapp-179f8-default-rtdb.firebaseio.com/calls/"
                                    + callId + "/status.json?auth=" + token;
                            HttpURLConnection st =
                                (HttpURLConnection) new URL(stUrl).openConnection();
                            try {
                                st.setRequestMethod("PUT");
                                st.setConnectTimeout(5000);
                                st.setReadTimeout(5000);
                                st.setDoOutput(true);
                                st.setRequestProperty("Content-Type", "application/json");
                                st.getOutputStream().write("\"rejected\"".getBytes(StandardCharsets.UTF_8));
                                int stCode = st.getResponseCode();
                                Log.d("YaaroDecline", "status rejected HTTP " + stCode);
                            } finally {
                                st.disconnect();
                            }
                        }
                    } catch (Exception clearEx) {
                        Log.e("YaaroDecline", "local clear fail", clearEx);
                    }               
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

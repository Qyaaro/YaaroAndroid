package com.yaaro.app;

import android.Manifest;
import android.media.AudioManager;
import android.webkit.JavascriptInterface;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ProgressBar;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.firebase.messaging.FirebaseMessaging;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends AppCompatActivity {

    private static final String YAARO_URL = "https://qyaaro.github.io/yaaro-web/";
    private static final int PERMISSION_REQUEST_CODE = 1001;

    public static volatile boolean isAppForeground = false;

    private final ActivityResultLauncher<Intent> ringtonePickerLauncher =
        registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (result.getResultCode() == RESULT_OK
                        && result.getData() != null) {
                    Uri uri = result.getData().getParcelableExtra(
                        android.media.RingtoneManager.EXTRA_RINGTONE_PICKED_URI
                    );
                    YaaroRingtonePlayer.saveRingtone(this, uri);
                }
            }
        );

    private WebView webView;
    private ProgressBar progressBar;
    private PermissionRequest pendingWebPermissionRequest;
    private ValueCallback<Uri[]> filePathCallback;

    private final ActivityResultLauncher<Intent> fileChooserLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (filePathCallback == null) return;
                Uri[] results = null;
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    Intent data = result.getData();
                    if (data.getClipData() != null) {
                        int count = data.getClipData().getItemCount();
                        results = new Uri[count];
                        for (int i = 0; i < count; i++) {
                            results[i] = data.getClipData().getItemAt(i).getUri();
                        }
                    } else if (data.getData() != null) {
                        results = new Uri[]{data.getData()};
                    }
                }
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            });

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setBackgroundDrawable(
            new android.graphics.drawable.ColorDrawable(
                android.graphics.Color.WHITE
            )
        );
        setContentView(R.layout.activity_main);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
        );

        webView = findViewById(R.id.webview);
        progressBar = findViewById(R.id.progress);
        savePendingAcceptFromIntent(getIntent());

        fetchAndStoreFcmToken();
        setupWebView();
        ensurePermissionsThenLoad();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        savePendingAcceptFromIntent(intent);

        if (webView != null) {
            webView.evaluateJavascript(
                "if (typeof checkNativeAccept === 'function') checkNativeAccept();" +
                "if (typeof checkNativeDecline === 'function') checkNativeDecline();",
                null
            );
        }
    }

 private void savePendingAcceptFromIntent(Intent intent) {
        if (intent == null) return;

        String fcmAction = intent.getStringExtra(
            YaaroFirebaseMessagingService.EXTRA_FCM_ACTION
        );
        String callId = intent.getStringExtra(
            YaaroFirebaseMessagingService.EXTRA_CALL_ID
        );
        String action = intent.getAction();

        boolean isAccept =
            "accept".equals(fcmAction)
                || YaaroFirebaseMessagingService.ACTION_ACCEPT.equals(action);

        if (isAccept && callId != null && !callId.isEmpty()) {
            getSharedPreferences("yaaro", MODE_PRIVATE)
                .edit()
                .putString("pending_accept_call_id", callId)
                .apply();
        }
    }

    private void fetchAndStoreFcmToken() {
        try {
            FirebaseMessaging.getInstance().getToken()
                    .addOnCompleteListener(task -> {
                        if (!task.isSuccessful() || task.getResult() == null) return;
                        String token = task.getResult();
                        getSharedPreferences("yaaro", MODE_PRIVATE)
                                .edit()
                                .putString("fcm_token", token)
                                .apply();
                    });
        } catch (Exception ignored) {}
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void setupWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);

        webView.addJavascriptInterface(new Object() {

            @JavascriptInterface
            public void setFirebaseIdToken(String token) {
                getSharedPreferences("yaaro", MODE_PRIVATE)
                    .edit()
                    .putString("firebase_id_token", token == null ? "" : token)
                    .apply();
            }
            @JavascriptInterface
            public void setFirebaseRefreshToken(String token) {
                getSharedPreferences("yaaro", MODE_PRIVATE)
                    .edit()
                    .putString("firebase_refresh_token", token == null ? "" : token)
                    .apply();
            }
            
            @JavascriptInterface
            public void setFirebaseUid(String uid) {
                getSharedPreferences("yaaro", MODE_PRIVATE)
                    .edit()
                    .putString("firebase_uid", uid == null ? "" : uid)
                    .apply();
            }

            @JavascriptInterface
            public String getPendingCallId() {
                SharedPreferences sp = getSharedPreferences("yaaro", MODE_PRIVATE);
                String saved = sp.getString("pending_accept_call_id", "");
                if (saved != null && !saved.isEmpty()) return saved;

                Intent intent = MainActivity.this.getIntent();
                if (intent == null) return "";

                String action = intent.getStringExtra(
                    YaaroFirebaseMessagingService.EXTRA_FCM_ACTION
                );
                if (!"accept".equals(action)) return "";

                String callId = intent.getStringExtra(
                    YaaroFirebaseMessagingService.EXTRA_CALL_ID
                );
                return callId != null ? callId : "";
            }

            @JavascriptInterface
            public void completePendingAccept(String completedCallId) {
                if (completedCallId == null || completedCallId.isEmpty()) return;

                getSharedPreferences("yaaro", MODE_PRIVATE)
                    .edit()
                    .remove("pending_accept_call_id")
                    .apply();

                runOnUiThread(() -> {
                    Intent intent = getIntent();
                    if (intent == null) return;

                    String action = intent.getStringExtra(
                        YaaroFirebaseMessagingService.EXTRA_FCM_ACTION
                    );
                    String callId = intent.getStringExtra(
                        YaaroFirebaseMessagingService.EXTRA_CALL_ID
                    );

                    if (!"accept".equals(action) ||
                        !completedCallId.equals(callId)) return;

                    intent.removeExtra(
                        YaaroFirebaseMessagingService.EXTRA_FCM_ACTION
                    );
                    intent.removeExtra(
                        YaaroFirebaseMessagingService.EXTRA_CALL_ID
                    );

                    YaaroRingtonePlayer.stop();
                });
            }

            @JavascriptInterface
            public String getPendingDeclineCallId() {
                Intent intent = MainActivity.this.getIntent();
                if (intent == null) return "";

                String action = intent.getStringExtra(
                    YaaroFirebaseMessagingService.EXTRA_FCM_ACTION
                );
                if (!"decline".equals(action)) return "";

                String callId = intent.getStringExtra(
                    YaaroFirebaseMessagingService.EXTRA_CALL_ID
                );
                return callId != null ? callId : "";
            }

            @JavascriptInterface
            public void setSpeakerphoneOn(boolean on) {
                runOnUiThread(() -> {
                    try {
                        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                        if (am != null) {
                            am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                            am.setSpeakerphoneOn(on);
                        }
                    } catch (Exception ignored) {}
                });
            }

            @JavascriptInterface
            public void chooseRingtone() {
                runOnUiThread(() -> {
                    try {
                        Intent intent = new Intent(
                            android.media.RingtoneManager.ACTION_RINGTONE_PICKER
                        );
                        intent.putExtra(
                            android.media.RingtoneManager.EXTRA_RINGTONE_TYPE,
                            android.media.RingtoneManager.TYPE_RINGTONE
                        );
                        intent.putExtra(
                            android.media.RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT,
                            false
                        );
                        ringtonePickerLauncher.launch(intent);
                    } catch (Exception e) {
                        android.util.Log.e("YaaroRingtone", "Picker failed", e);
                    }
                });
            }

            @JavascriptInterface
            public void stopRingtone() {
                runOnUiThread(() -> YaaroRingtonePlayer.stop());
            }

            @JavascriptInterface
            public String getFcmToken() {
                SharedPreferences sp = getSharedPreferences("yaaro", MODE_PRIVATE);
                String t = sp.getString("fcm_token", "");
                return t != null ? t : "";
            }
        }, "YaaroAndroid");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if ("https".equals(request.getUrl().getScheme())) {
                    return false;
                }
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                progressBar.setVisibility(View.VISIBLE);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                progressBar.setVisibility(View.GONE);
                view.evaluateJavascript(
                    "if (typeof checkNativeAccept === 'function') checkNativeAccept();" +
                    "if (typeof checkNativeDecline === 'function') checkNativeDecline();",
                    null
                );
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> {
                    if (hasAllPermissions()) {
                        request.grant(request.getResources());
                    } else {
                        pendingWebPermissionRequest = request;
                        requestAndroidPermissions();
                    }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback,
                                             FileChooserParams fileChooserParams) {
                if (MainActivity.this.filePathCallback != null) {
                    MainActivity.this.filePathCallback.onReceiveValue(null);
                }
                MainActivity.this.filePathCallback = filePathCallback;
                Intent intent = fileChooserParams.createIntent();
                try {
                    if (fileChooserParams.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    }
                    fileChooserLauncher.launch(intent);
                } catch (Exception e) {
                    MainActivity.this.filePathCallback = null;
                    return false;
                }
                return true;
            }

            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (newProgress >= 100) {
                    progressBar.setVisibility(View.GONE);
                } else {
                    progressBar.setVisibility(View.VISIBLE);
                    progressBar.setProgress(newProgress);
                }
            }
        });
    }

    private void ensurePermissionsThenLoad() {
        webView.loadUrl(YAARO_URL);
        if (!hasAllPermissions()) {
            requestAndroidPermissions();
        }
    }

    private boolean hasAllPermissions() {
        for (String p : getRequiredPermissions()) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    private String[] getRequiredPermissions() {
        List<String> list = new ArrayList<>();
        list.add(Manifest.permission.CAMERA);
        list.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33) {
            list.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        return list.toArray(new String[0]);
    }

    private void requestAndroidPermissions() {
        ActivityCompat.requestPermissions(this, getRequiredPermissions(), PERMISSION_REQUEST_CODE);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSION_REQUEST_CODE) {
            if (pendingWebPermissionRequest != null && hasAllPermissions()) {
                pendingWebPermissionRequest.grant(pendingWebPermissionRequest.getResources());
                pendingWebPermissionRequest = null;
            } else if (pendingWebPermissionRequest != null) {
                pendingWebPermissionRequest.deny();
                pendingWebPermissionRequest = null;
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        isAppForeground = true;
        if (webView != null) {
            webView.onResume();
            webView.evaluateJavascript(
                "if (typeof checkNativeAccept === 'function') checkNativeAccept();",
                null
            );
        }
    }

    @Override
    protected void onPause() {
        isAppForeground = false;
        if (webView != null) webView.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
            filePathCallback = null;
        }
        if (webView != null) {
            webView.loadUrl("about:blank");
            webView.stopLoading();
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}

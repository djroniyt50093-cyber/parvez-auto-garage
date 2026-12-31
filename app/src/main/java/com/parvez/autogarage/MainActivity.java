package com.parvez.autogarage;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import com.journeyapps.barcodescanner.ScanContract;
import com.journeyapps.barcodescanner.ScanOptions;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executor;

public class MainActivity extends AppCompatActivity {

    private static final String PREFS_NAME = "parvez_garage_prefs";
    private static final String KEY_DATA = "app_state_json";

    private WebView webView;
    private LocalWebServer localWebServer;
    private String pendingBackupContent = null;
    private ActivityResultLauncher<Intent> createBackupLauncher;
    private ActivityResultLauncher<Intent> openBackupLauncher;
    private ActivityResultLauncher<ScanOptions> qrScanLauncher;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        setContentView(webView);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setDatabaseEnabled(true);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);

        webView.setWebViewClient(new WebViewClient());
        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");

        // Local Backup Export via Storage Access Framework
        createBackupLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (result.getResultCode() == RESULT_OK && result.getData() != null && pendingBackupContent != null) {
                    Uri uri = result.getData().getData();
                    if (uri != null) {
                        try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                            if (os != null) {
                                os.write(pendingBackupContent.getBytes(StandardCharsets.UTF_8));
                                os.flush();
                                Toast.makeText(this, "ব্যাকআপ ফাইল সফলভাবে সেভ হয়েছে!", Toast.LENGTH_SHORT).show();
                            }
                        } catch (Exception e) {
                            Toast.makeText(this, "ব্যাকআপ সেভ করতে সমস্যা হয়েছে", Toast.LENGTH_SHORT).show();
                        }
                    }
                }
            }
        );

        // Local Backup Restore
        openBackupLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    Uri uri = result.getData().getData();
                    if (uri != null) {
                        try (InputStream is = getContentResolver().openInputStream(uri);
                             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                            StringBuilder sb = new StringBuilder();
                            String line;
                            while ((line = br.readLine()) != null) sb.append(line).append("\n");
                            String json = sb.toString();
                            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                .edit().putString(KEY_DATA, json).apply();
                            String escaped = JSONObject.quote(json);
                            runOnUiThread(() -> webView.evaluateJavascript("window.onBackupRestoredFromNative(" + escaped + ")", null));
                        } catch (Exception e) {
                            Toast.makeText(this, "ব্যাকআপ ফাইল পড়া যায়নি!", Toast.LENGTH_SHORT).show();
                        }
                    }
                }
            }
        );

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(function(){" +
                        "if(document.getElementById('modal2-backdrop').classList.contains('open')){closeModal2();return true;}" +
                        "if(document.getElementById('modal-backdrop').classList.contains('open')){closeModal();return true;}" +
                        "return false;" +
                    "})()",
                    value -> {
                        if (!"true".equals(value)) {
                            finish();
                        }
                    }
                );
            }
        });

        qrScanLauncher = registerForActivityResult(
            new ScanContract(),
            result -> {
                if (result.getContents() != null) {
                    String qr = JSONObject.quote(result.getContents());
                    runOnUiThread(() -> webView.evaluateJavascript("window.onQrScanned(" + qr + ")", null));
                }
            }
        );

        localWebServer = new LocalWebServer(this, () -> runOnUiThread(() -> {
            webView.evaluateJavascript("if(typeof window.onRemoteDataUpdated==='function'){window.onRemoteDataUpdated();}", null);
        }));
        localWebServer.start();
        try {
            Intent svc = new Intent(this, SyncForegroundService.class);
            ContextCompat.startForegroundService(this, svc);
        } catch (Exception ignored) {}

        webView.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onDestroy() {
        if (localWebServer != null) localWebServer.stop();
        super.onDestroy();
    }

    private void showBiometricPrompt() {
        BiometricManager bm = BiometricManager.from(this);
        int canAuth = bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
            runOnUiThread(() -> webView.evaluateJavascript("window.onFingerprintFailed('এই ফোনে ফিঙ্গারপ্রিন্ট সেট করা নেই')", null));
            return;
        }
        Executor executor = ContextCompat.getMainExecutor(this);
        BiometricPrompt prompt = new BiometricPrompt(this, executor, new BiometricPrompt.AuthenticationCallback() {
            @Override
            public void onAuthenticationSucceeded(@NonNull BiometricPrompt.AuthenticationResult result) {
                super.onAuthenticationSucceeded(result);
                runOnUiThread(() -> webView.evaluateJavascript("window.onFingerprintSuccess()", null));
            }

            @Override
            public void onAuthenticationError(int errorCode, @NonNull CharSequence errString) {
                super.onAuthenticationError(errorCode, errString);
                String msg = JSONObject.quote("পাসওয়ার্ড দিয়ে লগইন করুন");
                runOnUiThread(() -> webView.evaluateJavascript("window.onFingerprintFailed(" + msg + ")", null));
            }

            @Override
            public void onAuthenticationFailed() {
                super.onAuthenticationFailed();
            }
        });

        BiometricPrompt.PromptInfo info = new BiometricPrompt.PromptInfo.Builder()
            .setTitle("পারভেজ অটো গ্যারেজ")
            .setSubtitle("অ্যাপ আনলক করতে ফিঙ্গারপ্রিন্ট দিন")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK | BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            .build();

        prompt.authenticate(info);
    }

    public class AndroidBridge {
        @JavascriptInterface
        public void saveData(String json) {
            SharedPreferences sp = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            sp.edit().putString(KEY_DATA, json).apply();
        }

        @JavascriptInterface
        public String loadData() {
            SharedPreferences sp = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            return sp.getString(KEY_DATA, "");
        }

        @JavascriptInterface
        public void authenticateFingerprint() {
            runOnUiThread(() -> showBiometricPrompt());
        }

        @JavascriptInterface
        public void exportBackup(String filename, String jsonContent) {
            pendingBackupContent = jsonContent;
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/json");
                intent.putExtra(Intent.EXTRA_TITLE, filename);
                createBackupLauncher.launch(intent);
            });
        }

        @JavascriptInterface
        public void shareToGoogleDrive(String filename, String jsonContent) {
            runOnUiThread(() -> {
                try {
                    File backupDir = new File(getCacheDir(), "backups");
                    if (!backupDir.exists()) backupDir.mkdirs();
                    File file = new File(backupDir, filename);
                    try (FileOutputStream fos = new FileOutputStream(file)) {
                        fos.write(jsonContent.getBytes(StandardCharsets.UTF_8));
                    }
                    Uri uri = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".fileprovider", file);
                    Intent share = new Intent(Intent.ACTION_SEND);
                    share.setType("application/json");
                    share.putExtra(Intent.EXTRA_STREAM, uri);
                    share.putExtra(Intent.EXTRA_SUBJECT, "পারভেজ অটো গ্যারেজ ব্যাকআপ");
                    share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    // Prefer Google Drive if installed
                    share.setPackage("com.google.android.apps.docs");
                    try {
                        startActivity(share);
                    } catch (Exception e) {
                        share.setPackage(null);
                        startActivity(Intent.createChooser(share, "ব্যাকআপ শেয়ার করুন (Google Drive বেছে নিন)"));
                    }
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Google ড্রাইভে শেয়ার করা যায়নি", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void printA4Pdf(String jobName) {
            runOnUiThread(() -> {
                try {
                    PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
                    if (pm == null) {
                        Toast.makeText(MainActivity.this, "প্রিন্ট সার্ভিস পাওয়া যায়নি", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    PrintDocumentAdapter adapter = webView.createPrintDocumentAdapter(jobName);
                    PrintAttributes attrs = new PrintAttributes.Builder()
                        .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                        .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
                        .build();
                    pm.print(jobName, adapter, attrs);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "PDF তৈরি করা যায়নি", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void syncWithServer(String serverUrl, String pairingCode, String jsonPayload) {
            new Thread(() -> {
                HttpURLConnection conn = null;
                try {
                    URL url = new URL(serverUrl);
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setRequestMethod("POST");
                    conn.setConnectTimeout(6000);
                    conn.setReadTimeout(8000);
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                    conn.setRequestProperty("X-Pairing-Code", pairingCode);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(jsonPayload.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    }
                    int codeResp = conn.getResponseCode();
                    if (codeResp >= 200 && codeResp < 300) {
                        BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                        StringBuilder sb = new StringBuilder();
                        String line;
                        while ((line = br.readLine()) != null) sb.append(line);
                        br.close();
                        String escaped = JSONObject.quote(sb.toString());
                        runOnUiThread(() -> webView.evaluateJavascript("window.onSyncCompleted(true, 'সিঙ্ক সফল', " + escaped + ")", null));
                    } else {
                        String msg = JSONObject.quote("সার্ভার এরর: " + codeResp);
                        runOnUiThread(() -> webView.evaluateJavascript("window.onSyncCompleted(false, " + msg + ", null)", null));
                    }
                } catch (Exception e) {
                    String msg = JSONObject.quote("অফলাইনে আছে — ডেটা কিউতে সুরক্ষিত");
                    runOnUiThread(() -> webView.evaluateJavascript("window.onSyncCompleted(false, " + msg + ", null)", null));
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }).start();
        }

        @JavascriptInterface
        public void startQrScan() {
            runOnUiThread(() -> {
                try {
                    ScanOptions opts = new ScanOptions();
                    opts.setPrompt("কম্পিউটারের QR কোড স্ক্যান করুন");
                    opts.setBeepEnabled(true);
                    opts.setOrientationLocked(true);
                    qrScanLauncher.launch(opts);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "ক্যামেরা চালু করা যায়নি", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void approveQrSession(String sessionId) {
            LocalWebServer.approveQrSession(MainActivity.this, sessionId);
        }

        @JavascriptInterface
        public String getConnectedSessions() {
            return LocalWebServer.getSessionsJson(MainActivity.this);
        }

        @JavascriptInterface
        public void revokeSession(String token) {
            LocalWebServer.revokeSession(MainActivity.this, token);
        }

        @JavascriptInterface
        public String getServerUrl() {
            return "http://" + LocalWebServer.getLocalIpAddress() + ":8080";
        }

        @JavascriptInterface
        public void pickBackupFile() {
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                openBackupLauncher.launch(intent);
            });
        }
    }
}

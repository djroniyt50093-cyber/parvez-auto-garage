package com.parvez.autogarage;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

public class LocalWebServer {
    private static final int PORT = 8080;
    private static final String PREFS_NAME = "parvez_garage_prefs";
    private static final String KEY_DATA = "app_state_json";
    private static final String KEY_SESSIONS = "active_pc_sessions_json";

    // Maps qrSessionId -> issued persistent PC token
    private static final Map<String, String> APPROVED_QR_TOKENS = Collections.synchronizedMap(new HashMap<>());

    private final Context context;
    private final Runnable onDataUpdated;
    private ServerSocket serverSocket;
    private volatile boolean running = false;

    public LocalWebServer(Context context, Runnable onDataUpdated) {
        this.context = context.getApplicationContext();
        this.onDataUpdated = onDataUpdated;
    }

    public static void approveQrSession(Context ctx, String sessionId) {
        if (sessionId != null && !sessionId.isEmpty()) {
            String token = "pc_" + Long.toString(System.currentTimeMillis(), 36) + "_" + Math.abs(sessionId.hashCode());
            registerSession(ctx, token, "Chrome (QR Login)", "Same Wi-Fi");
            APPROVED_QR_TOKENS.put(sessionId.trim(), token);
        }
    }

    public static synchronized void registerSession(Context ctx, String token, String deviceName, String ip) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            JSONArray arr = new JSONArray(sp.getString(KEY_SESSIONS, "[]"));
            JSONObject obj = new JSONObject();
            obj.put("token", token);
            obj.put("deviceName", deviceName != null && !deviceName.isEmpty() ? deviceName : "PC Browser");
            obj.put("ip", ip != null ? ip : "");
            obj.put("loginTime", System.currentTimeMillis());
            arr.put(obj);
            sp.edit().putString(KEY_SESSIONS, arr.toString()).apply();
        } catch (Exception ignored) {}
    }

    public static synchronized boolean isValidSession(Context ctx, String token) {
        if (token == null || token.isEmpty()) return false;
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            JSONArray arr = new JSONArray(sp.getString(KEY_SESSIONS, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && token.equals(o.optString("token"))) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    public static synchronized void revokeSession(Context ctx, String token) {
        if (token == null || token.isEmpty()) return;
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            JSONArray arr = new JSONArray(sp.getString(KEY_SESSIONS, "[]"));
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && !token.equals(o.optString("token"))) next.put(o);
            }
            sp.edit().putString(KEY_SESSIONS, next.toString()).apply();
        } catch (Exception ignored) {}
    }

    public static synchronized String getSessionsJson(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return sp.getString(KEY_SESSIONS, "[]");
    }

    public void start() {
        if (running) return;
        running = true;
        new Thread(() -> {
            try {
                serverSocket = new ServerSocket(PORT);
                while (running) {
                    Socket client = serverSocket.accept();
                    new Thread(() -> handleClient(client)).start();
                }
            } catch (Exception ignored) {
            }
        }).start();
    }

    public void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
    }

    private String getQueryParam(String query, String key) {
        if (query == null || query.isEmpty()) return "";
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2 && kv[0].equals(key)) {
                try { return URLDecoder.decode(kv[1], "UTF-8"); } catch (Exception e) { return kv[1]; }
            }
        }
        return "";
    }

    private byte[] readRawLineBytes(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int b;
        while ((b = is.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') bos.write(b);
        }
        return bos.toByteArray();
    }

    private byte[] generateQrPng(String text, int size) throws Exception {
        QRCodeWriter writer = new QRCodeWriter();
        BitMatrix matrix = writer.encode(text, BarcodeFormat.QR_CODE, size, size);
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565);
        for (int x = 0; x < size; x++) {
            for (int y = 0; y < size; y++) {
                bmp.setPixel(x, y, matrix.get(x, y) ? Color.BLACK : Color.WHITE);
            }
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos);
        bmp.recycle();
        return bos.toByteArray();
    }

    private void handleClient(Socket socket) {
        try (InputStream is = new BufferedInputStream(socket.getInputStream());
             OutputStream os = socket.getOutputStream()) {
            String reqLine = new String(readRawLineBytes(is), StandardCharsets.UTF_8);
            if (reqLine.isEmpty()) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String fullPath = parts[1];
            String[] pq = fullPath.split("\\?", 2);
            String path = pq[0];
            String query = pq.length > 1 ? pq[1] : "";

            int contentLength = 0;
            String headerToken = "";
            while (true) {
                String hLine = new String(readRawLineBytes(is), StandardCharsets.UTF_8);
                if (hLine.isEmpty()) break;
                String low = hLine.toLowerCase();
                if (low.startsWith("content-length:")) {
                    try { contentLength = Integer.parseInt(hLine.substring(15).trim()); } catch (Exception ignored) {}
                } else if (low.startsWith("x-pc-token:")) {
                    headerToken = hLine.substring(11).trim();
                }
            }

            // Read exact UTF-8 byte body (fixes Bengali multi-byte hang!)
            byte[] bodyBytes = new byte[0];
            if (contentLength > 0) {
                bodyBytes = new byte[contentLength];
                int offset = 0;
                while (offset < contentLength) {
                    int r = is.read(bodyBytes, offset, contentLength - offset);
                    if (r == -1) break;
                    offset += r;
                }
            }
            String bodyStr = new String(bodyBytes, StandardCharsets.UTF_8);
            String clientIp = socket.getInetAddress() != null ? socket.getInetAddress().getHostAddress() : "";

            if ("OPTIONS".equalsIgnoreCase(method)) {
                sendResponse(os, "204 No Content", "text/plain", new byte[0]);
                return;
            }

            if ("/api/qr.png".equals(path)) {
                String session = getQueryParam(query, "session");
                String payload = "PARVEZ_QR|" + session + "|http://" + getLocalIpAddress() + ":" + PORT;
                byte[] png = generateQrPng(payload, 280);
                sendResponse(os, "200 OK", "image/png", png);
                return;
            }

            if ("/api/qr-status".equals(path)) {
                String session = getQueryParam(query, "session");
                String tok = APPROVED_QR_TOKENS.remove(session);
                JSONObject res = new JSONObject();
                res.put("approved", tok != null);
                if (tok != null) res.put("token", tok);
                sendResponse(os, "200 OK", "application/json; charset=UTF-8", res.toString().getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/api/register-session".equals(path) && "POST".equalsIgnoreCase(method)) {
                String devName = "Chrome PC";
                try {
                    JSONObject reqObj = new JSONObject(bodyStr);
                    devName = reqObj.optString("deviceName", "Chrome PC");
                } catch (Exception ignored) {}
                String tok = "pc_" + Long.toString(System.currentTimeMillis(), 36) + "_" + Math.abs(clientIp.hashCode());
                registerSession(context, tok, devName, clientIp);
                JSONObject res = new JSONObject();
                res.put("token", tok);
                sendResponse(os, "200 OK", "application/json; charset=UTF-8", res.toString().getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/api/revoke-session".equals(path) && "POST".equalsIgnoreCase(method)) {
                String tok = getQueryParam(query, "token");
                revokeSession(context, tok);
                sendResponse(os, "200 OK", "application/json; charset=UTF-8", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/api/data".equals(path) && "GET".equalsIgnoreCase(method)) {
                String tok = getQueryParam(query, "token");
                if (!tok.isEmpty() && !isValidSession(context, tok)) {
                    sendResponse(os, "200 OK", "application/json; charset=UTF-8", "{\"revoked\":true}".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                SharedPreferences sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                String data = sp.getString(KEY_DATA, "{}");
                sendResponse(os, "200 OK", "application/json; charset=UTF-8", data.getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/sync".equals(path) && "POST".equalsIgnoreCase(method)) {
                if (!headerToken.isEmpty() && !isValidSession(context, headerToken)) {
                    sendResponse(os, "200 OK", "application/json; charset=UTF-8", "{\"revoked\":true}".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                if (!bodyStr.isEmpty()) {
                    SharedPreferences sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                    sp.edit().putString(KEY_DATA, bodyStr).apply();
                    if (onDataUpdated != null) onDataUpdated.run();
                }
                sendResponse(os, "200 OK", "application/json; charset=UTF-8", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/logo.png".equals(path)) {
                byte[] img = readAssetBytes("logo.png");
                sendResponse(os, "200 OK", "image/png", img);
                return;
            }

            byte[] page = readAssetBytes("index.html");
            sendResponse(os, "200 OK", "text/html; charset=UTF-8", page);
        } catch (Exception ignored) {
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private byte[] readAssetBytes(String name) throws IOException {
        try (InputStream ais = context.getAssets().open(name);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] b = new byte[4096];
            int n;
            while ((n = ais.read(b)) != -1) bos.write(b, 0, n);
            return bos.toByteArray();
        }
    }

    private void sendResponse(OutputStream os, String status, String ctype, byte[] body) throws IOException {
        String header = "HTTP/1.1 " + status + "\r\n"
            + "Content-Type: " + ctype + "\r\n"
            + "Access-Control-Allow-Origin: *\r\n"
            + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
            + "Access-Control-Allow-Headers: Content-Type, X-Pairing-Code, X-PC-Token\r\n"
            + "Cache-Control: no-store\r\n"
            + "Content-Length: " + body.length + "\r\n"
            + "Connection: close\r\n\r\n";
        os.write(header.getBytes(StandardCharsets.UTF_8));
        os.write(body);
        os.flush();
    }

    public static String getLocalIpAddress() {
        try {
            java.util.Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (iface.isLoopback() || !iface.isUp()) continue;
                java.util.Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return "127.0.0.1";
    }
}

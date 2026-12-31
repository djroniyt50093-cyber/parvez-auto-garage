package com.parvez.autogarage;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public class LocalWebServer {
    private static final int PORT = 8080;
    private static final Set<String> APPROVED_SESSIONS = Collections.synchronizedSet(new HashSet<>());
    private final Context context;
    private final Runnable onDataUpdated;
    private ServerSocket serverSocket;
    private volatile boolean running = false;

    public LocalWebServer(Context context, Runnable onDataUpdated) {
        this.context = context.getApplicationContext();
        this.onDataUpdated = onDataUpdated;
    }

    public static void approveQrSession(String sessionId) {
        if (sessionId != null && !sessionId.isEmpty()) {
            APPROVED_SESSIONS.add(sessionId.trim());
        }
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
        try (InputStream is = socket.getInputStream();
             OutputStream os = socket.getOutputStream()) {
            BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
            String reqLine = br.readLine();
            if (reqLine == null || reqLine.isEmpty()) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String fullPath = parts[1];
            String[] pq = fullPath.split("\\?", 2);
            String path = pq[0];
            String query = pq.length > 1 ? pq[1] : "";

            int contentLength = 0;
            String line;
            while ((line = br.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase().startsWith("content-length:")) {
                    try { contentLength = Integer.parseInt(line.substring(15).trim()); } catch (Exception ignored) {}
                }
            }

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
                boolean ok = APPROVED_SESSIONS.remove(session);
                String json = "{\"approved\":" + ok + "}";
                sendResponse(os, "200 OK", "application/json; charset=UTF-8", json.getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/api/data".equals(path) && "GET".equalsIgnoreCase(method)) {
                SharedPreferences sp = context.getSharedPreferences("parvez_garage_prefs", Context.MODE_PRIVATE);
                String data = sp.getString("app_state_json", "{}");
                sendResponse(os, "200 OK", "application/json; charset=UTF-8", data.getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/sync".equals(path) && "POST".equalsIgnoreCase(method)) {
                char[] buf = new char[contentLength];
                int read = 0;
                while (read < contentLength) {
                    int r = br.read(buf, read, contentLength - read);
                    if (r == -1) break;
                    read += r;
                }
                String body = new String(buf, 0, read);
                SharedPreferences sp = context.getSharedPreferences("parvez_garage_prefs", Context.MODE_PRIVATE);
                sp.edit().putString("app_state_json", body).apply();
                if (onDataUpdated != null) onDataUpdated.run();
                sendResponse(os, "200 OK", "application/json; charset=UTF-8", body.getBytes(StandardCharsets.UTF_8));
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
            + "Access-Control-Allow-Headers: Content-Type, X-Pairing-Code\r\n"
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

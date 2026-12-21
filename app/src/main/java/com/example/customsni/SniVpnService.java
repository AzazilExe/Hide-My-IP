package com.example.customsni;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.net.ProxyInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import androidx.core.app.NotificationCompat;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class SniVpnService extends VpnService {
    private static final String CHANNEL_ID = "custom_sni_vpn";
    private static final int NOTIFICATION_ID = 1001;
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int SOCKET_TIMEOUT_MS = 60000;
    private static final int BUFFER_SIZE = 16384;
    private static final int MAX_CLIENT_HELLO_BYTES = 16384;

    private ParcelFileDescriptor vpnInterface;
    private ServerSocket proxyServer;
    private ExecutorService executor;
    private volatile boolean isRunning = false;
    private String customSni = "";
    private String upstreamHost = null;
    private int upstreamPort = -1;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "STOP".equals(intent.getAction())) {
            stopVpn();
            return START_NOT_STICKY;
        }
        if (intent != null) {
            String sni = intent.getStringExtra("SNI");
            customSni = sni != null ? sni.trim() : "";
            parseUpstreamProxy(intent.getStringExtra("PROXY"));
        }
        startForegroundNotification();
        startVpn();
        return START_STICKY;
    }

    private void startForegroundNotification() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID,
                        "Custom SNI VPN",
                        NotificationManager.IMPORTANCE_LOW
                );
                NotificationManager manager = getSystemService(NotificationManager.class);
                if (manager != null) {
                    manager.createNotificationChannel(channel);
                }
            }

            String text;
            if (upstreamHost != null && upstreamPort > 0) {
                text = customSni.isEmpty()
                        ? "Proxy: " + upstreamHost + ":" + upstreamPort
                        : "Proxy: " + upstreamHost + ":" + upstreamPort + " | SNI: " + customSni;
            } else {
                text = "Connected (Direct Internet)";
            }

            Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                    .setContentTitle("Custom SNI VPN")
                    .setContentText(text)
                    .setSmallIcon(android.R.drawable.ic_lock_lock)
                    .setOngoing(true)
                    .build();

            startForeground(NOTIFICATION_ID, notification);
        } catch (Exception ignored) {
            // Keep service running even if notification permission is restricted
        }
    }

    private void parseUpstreamProxy(String rawProxy) {
        upstreamHost = null;
        upstreamPort = -1;
        if (rawProxy == null) {
            return;
        }
        String trimmed = rawProxy.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        int lastColon = trimmed.lastIndexOf(':');
        if (lastColon <= 0 || lastColon == trimmed.length() - 1) {
            return;
        }
        try {
            String host = trimmed.substring(0, lastColon).trim();
            int port = Integer.parseInt(trimmed.substring(lastColon + 1).trim());
            if (!host.isEmpty() && port > 0 && port <= 65535) {
                upstreamHost = host;
                upstreamPort = port;
            }
        } catch (NumberFormatException ignored) {
            upstreamHost = null;
            upstreamPort = -1;
        }
    }

    private void startVpn() {
        if (isRunning) {
            return;
        }
        try {
            Builder builder = new Builder();
            builder.setSession("CustomSNI")
                    .addAddress("10.0.0.2", 32);

            boolean useUpstreamProxy = (upstreamHost != null && upstreamPort > 0);
            if (useUpstreamProxy) {
                InetAddress ipv4Loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
                proxyServer = new ServerSocket(0, 64, ipv4Loopback);
                int proxyPort = proxyServer.getLocalPort();

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    builder.setHttpProxy(ProxyInfo.buildDirectProxy("127.0.0.1", proxyPort));
                }
            }

            vpnInterface = builder.establish();
            if (vpnInterface == null) {
                closeProxyServer();
                stopSelf();
                return;
            }

            isRunning = true;
            if (useUpstreamProxy && proxyServer != null) {
                executor = Executors.newCachedThreadPool();
                executor.execute(this::acceptLoop);
            }
        } catch (IOException e) {
            stopVpn();
        }
    }

    private void acceptLoop() {
        while (isRunning && proxyServer != null && !proxyServer.isClosed()) {
            try {
                Socket client = proxyServer.accept();
                if (!isRunning) {
                    closeQuietly(client);
                    break;
                }
                executor.execute(() -> handleClient(client));
            } catch (IOException e) {
                if (isRunning) {
                    e.printStackTrace();
                }
            }
        }
    }

    private void handleClient(Socket client) {
        Socket remote = null;
        try {
            client.setSoTimeout(SOCKET_TIMEOUT_MS);
            InputStream clientIn = client.getInputStream();
            OutputStream clientOut = client.getOutputStream();

            String requestLine = readLineAscii(clientIn);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }

            String[] parts = requestLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "";

            StringBuilder headers = new StringBuilder();
            String line;
            while ((line = readLineAscii(clientIn)) != null && !line.isEmpty()) {
                if (line.toLowerCase().startsWith("proxy-connection:")) {
                    continue;
                }
                headers.append(line).append("\r\n");
            }

            if (upstreamHost != null && upstreamPort > 0) {
                remote = connectProtected(upstreamHost, upstreamPort);
                InputStream remoteIn = remote.getInputStream();
                OutputStream remoteOut = remote.getOutputStream();

                String forwardReq = requestLine + "\r\n" + headers + "\r\n";
                remoteOut.write(forwardReq.getBytes(StandardCharsets.ISO_8859_1));
                remoteOut.flush();

                if ("CONNECT".equalsIgnoreCase(method) && !customSni.isEmpty()) {
                    // Forward proxy response headers (e.g., HTTP/1.1 200 Connection Established)
                    byte[] proxyResp = readHttpHeadersRaw(remoteIn);
                    if (proxyResp == null || proxyResp.length == 0) {
                        return;
                    }
                    clientOut.write(proxyResp);
                    clientOut.flush();

                    String statusLine = new String(proxyResp, StandardCharsets.ISO_8859_1);
                    if (statusLine.contains(" 200 ")) {
                        byte[] clientHello = readFirstTlsRecord(clientIn);
                        if (clientHello != null && clientHello.length > 0) {
                            byte[] patched = rewriteTlsSni(clientHello, customSni);
                            remoteOut.write(patched);
                            remoteOut.flush();
                        }
                    }
                }

                relayBidirectional(clientIn, clientOut, remoteIn, remoteOut);
            }
        } catch (Exception ignored) {
            // Connection dropped or timed out
        } finally {
            closeQuietly(remote);
            closeQuietly(client);
        }
    }

    private byte[] readHttpHeadersRaw(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int prev3 = 0, prev2 = 0, prev1 = 0, b;
        while ((b = in.read()) != -1) {
            out.write(b);
            if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') {
                break;
            }
            if (prev1 == '\n' && b == '\n') {
                break;
            }
            prev3 = prev2;
            prev2 = prev1;
            prev1 = b;
            if (out.size() > 16384) {
                break;
            }
        }
        return out.size() > 0 ? out.toByteArray() : null;
    }

    private byte[] readFirstTlsRecord(InputStream in) throws IOException {
        byte[] header = new byte[5];
        int first = in.read();
        if (first == -1) {
            return null;
        }
        header[0] = (byte) first;
        if (first != 0x16) {
            // Not a TLS Handshake record; pass through what we read
            return new byte[]{header[0]};
        }
        if (!readFully(in, header, 1, 4)) {
            return null;
        }
        int recLen = readU16(header, 3);
        if (recLen <= 0 || recLen > MAX_CLIENT_HELLO_BYTES) {
            return header;
        }
        byte[] full = new byte[5 + recLen];
        System.arraycopy(header, 0, full, 0, 5);
        if (!readFully(in, full, 5, recLen)) {
            return full;
        }
        return full;
    }

    private boolean readFully(InputStream in, byte[] buf, int offset, int length) throws IOException {
        int total = 0;
        while (total < length) {
            int n = in.read(buf, offset + total, length - total);
            if (n == -1) {
                return false;
            }
            total += n;
        }
        return true;
    }

    private byte[] rewriteTlsSni(byte[] data, String newSni) {
        try {
            if (data == null || data.length < 43) {
                return data;
            }
            if ((data[0] & 0xFF) != 0x16) { // TLS Handshake
                return data;
            }
            int recLen = readU16(data, 3);
            if (5 + recLen != data.length) {
                return data;
            }
            if ((data[5] & 0xFF) != 0x01) { // ClientHello
                return data;
            }
            int hsLen = readU24(data, 6);
            int pos = 9; // start of client_version
            pos += 2; // client_version
            pos += 32; // random

            if (pos >= data.length) {
                return data;
            }
            int sessionIdLen = data[pos] & 0xFF;
            pos += 1 + sessionIdLen;

            if (pos + 2 > data.length) {
                return data;
            }
            int cipherSuitesLen = readU16(data, pos);
            pos += 2 + cipherSuitesLen;

            if (pos + 1 > data.length) {
                return data;
            }
            int compMethodsLen = data[pos] & 0xFF;
            pos += 1 + compMethodsLen;

            if (pos + 2 > data.length) {
                return data;
            }
            int extTotalPos = pos;
            int extTotalLen = readU16(data, pos);
            pos += 2;
            int extEnd = pos + extTotalLen;
            if (extEnd > data.length) {
                return data;
            }

            while (pos + 4 <= extEnd) {
                int extType = readU16(data, pos);
                int extLen = readU16(data, pos + 2);
                int extDataEnd = pos + 4 + extLen;
                if (extDataEnd > extEnd) {
                    return data;
                }
                if (extType == 0x0000) { // server_name (SNI)
                    byte[] sniBytes = newSni.getBytes(StandardCharsets.US_ASCII);
                    int newListLen = 1 + 2 + sniBytes.length;
                    int newExtDataLen = 2 + newListLen;
                    byte[] newExt = new byte[4 + newExtDataLen];
                    writeU16(newExt, 0, 0x0000);
                    writeU16(newExt, 2, newExtDataLen);
                    writeU16(newExt, 4, newListLen);
                    newExt[6] = 0x00; // host_name
                    writeU16(newExt, 7, sniBytes.length);
                    System.arraycopy(sniBytes, 0, newExt, 9, sniBytes.length);

                    int delta = newExt.length - (4 + extLen);
                    byte[] out = new byte[data.length + delta];
                    System.arraycopy(data, 0, out, 0, pos);
                    System.arraycopy(newExt, 0, out, pos, newExt.length);
                    System.arraycopy(data, extDataEnd, out, pos + newExt.length, data.length - extDataEnd);

                    writeU16(out, 3, recLen + delta);
                    writeU24(out, 6, hsLen + delta);
                    writeU16(out, extTotalPos, extTotalLen + delta);
                    return out;
                }
                pos = extDataEnd;
            }
        } catch (Exception ignored) {
            return data;
        }
        return data;
    }

    private int readU16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private int readU24(byte[] b, int off) {
        return ((b[off] & 0xFF) << 16) | ((b[off + 1] & 0xFF) << 8) | (b[off + 2] & 0xFF);
    }

    private void writeU16(byte[] b, int off, int val) {
        b[off] = (byte) ((val >>> 8) & 0xFF);
        b[off + 1] = (byte) (val & 0xFF);
    }

    private void writeU24(byte[] b, int off, int val) {
        b[off] = (byte) ((val >>> 16) & 0xFF);
        b[off + 1] = (byte) ((val >>> 8) & 0xFF);
        b[off + 2] = (byte) (val & 0xFF);
    }

    private Socket connectProtected(String host, int port) throws IOException {
        Socket socket = new Socket();
        protect(socket);
        socket.setSoTimeout(SOCKET_TIMEOUT_MS);
        socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
        return socket;
    }

    private void relayBidirectional(
            InputStream clientIn,
            OutputStream clientOut,
            InputStream remoteIn,
            OutputStream remoteOut
    ) {
        Thread up = new Thread(() -> pipe(clientIn, remoteOut));
        up.setDaemon(true);
        up.start();
        pipe(remoteIn, clientOut);
        try {
            up.join(1000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private void pipe(InputStream in, OutputStream out) {
        byte[] buffer = new byte[BUFFER_SIZE];
        try {
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                out.flush();
            }
        } catch (IOException ignored) {
            // Stream closed
        }
    }

    private String readLineAscii(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                baos.write(b);
            }
        }
        if (b == -1 && baos.size() == 0) {
            return null;
        }
        return baos.toString(StandardCharsets.ISO_8859_1.name());
    }

    private void closeProxyServer() {
        if (proxyServer != null) {
            try {
                proxyServer.close();
            } catch (IOException ignored) {
            }
            proxyServer = null;
        }
    }

    private void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void stopVpn() {
        isRunning = false;
        closeProxyServer();
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        if (vpnInterface != null) {
            try {
                vpnInterface.close();
            } catch (IOException ignored) {
            }
            vpnInterface = null;
        }
        try {
            stopForeground(true);
        } catch (Exception ignored) {
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stopVpn();
        super.onDestroy();
    }
}

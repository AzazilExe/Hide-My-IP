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

            String text = (upstreamHost != null && upstreamPort > 0)
                    ? "Connected via Proxy: " + upstreamHost + ":" + upstreamPort
                    : "Connected (Direct Internet)";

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
                OutputStream remoteOut = remote.getOutputStream();
                String forwardReq = requestLine + "\r\n" + headers + "\r\n";
                remoteOut.write(forwardReq.getBytes(StandardCharsets.ISO_8859_1));
                remoteOut.flush();
                relayBidirectional(clientIn, clientOut, remote.getInputStream(), remoteOut);
            }
        } catch (Exception ignored) {
            // Connection dropped or timed out
        } finally {
            closeQuietly(remote);
            closeQuietly(client);
        }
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

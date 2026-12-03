package com.kingver.relay;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * 与中继服务器的 WebSocket 连接：负责入房、断线重连、二进制透传。
 */
public class RelayClient {

    public interface Listener {
        void onRelayConnected();
        void onRelayDisconnected();
        void onRelayData(byte[] data, int len);
        void onRelayPeers(String[] peers);
        void onRelayPeer(String name, boolean joined);
        void onRelayLog(String msg);
    }

    private final String url;
    private final String room;
    private final String name;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final OkHttpClient http;

    private volatile WebSocket ws;
    private volatile boolean joined = false;
    private volatile boolean running = false;
    private int retry = 0;

    public RelayClient(String url, String room, String name, Listener l) {
        this.url = url;
        this.room = room;
        this.name = name;
        this.listener = l;
        this.http = new OkHttpClient.Builder()
                .pingInterval(20, TimeUnit.SECONDS)
                .connectTimeout(8, TimeUnit.SECONDS)
                .build();
    }

    public boolean isConnected() { return joined; }

    public void start() {
        running = true;
        connect();
    }

    public void stop() {
        running = false;
        joined = false;
        WebSocket w = ws;
        ws = null;
        if (w != null) {
            try { w.close(1000, "bye"); } catch (Exception ignored) {}
        }
        try { http.dispatcher().executorService().shutdown(); } catch (Exception ignored) {}
    }

    private void connect() {
        if (!running) return;
        listener.onRelayLog("连接服务器 " + url);
        Request req = new Request.Builder().url(url).build();
        ws = http.newWebSocket(req, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                listener.onRelayLog("已连接服务器，入房 " + room);
                try {
                    JSONObject o = new JSONObject();
                    o.put("t", "join");
                    o.put("room", room);
                    o.put("name", name);
                    webSocket.send(o.toString());
                } catch (Exception e) {
                    listener.onRelayLog("入房消息构造失败");
                }
            }

            @Override
            public void onMessage(WebSocket webSocket, String text) {
                try {
                    JSONObject o = new JSONObject(text);
                    String t = o.optString("t");
                    if ("joined".equals(t)) {
                        joined = true;
                        retry = 0;
                        org.json.JSONArray arr = o.optJSONArray("peers");
                        String[] names = new String[arr == null ? 0 : arr.length()];
                        for (int i = 0; i < names.length; i++) names[i] = arr.optString(i);
                        listener.onRelayPeers(names);
                        listener.onRelayConnected();
                        listener.onRelayLog("已进入房间 " + room);
                    } else if ("peer_join".equals(t)) {
                        listener.onRelayPeer(o.optString("name"), true);
                    } else if ("peer_leave".equals(t)) {
                        listener.onRelayPeer(o.optString("name"), false);
                    } else if ("error".equals(t)) {
                        listener.onRelayLog("服务器拒绝: " + o.optString("code"));
                    }
                } catch (Exception ignored) {}
            }

            @Override
            public void onMessage(WebSocket webSocket, ByteString bytes) {
                byte[] d = bytes.toByteArray();
                listener.onRelayData(d, d.length);
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                joined = false;
                listener.onRelayDisconnected();
                listener.onRelayLog("连接断开: " + (t == null ? "未知" : t.getMessage()));
                scheduleRetry();
            }

            @Override
            public void onClosed(WebSocket webSocket, int code, String reason) {
                joined = false;
                listener.onRelayDisconnected();
                scheduleRetry();
            }
        });
    }

    private void scheduleRetry() {
        if (!running) return;
        // 退避到 60 秒：服务器长时间不可达时，频繁重连会让射频和 CPU 一直有事做。
        // 每次还加 0~30% 的抖动，避免和别的客户端同时醒来。
        int cap = 60000;
        int base = Math.min(cap, 1000 << Math.min(retry, 6)); // 1,2,4,8,16,32,60…
        int delay = base + (int) (Math.random() * base * 0.3);
        retry = Math.min(retry + 1, 7);
        listener.onRelayLog("重连将在 " + (delay / 1000) + " 秒后");
        main.postDelayed(this::connect, delay);
    }

    public boolean send(byte[] frame) {
        WebSocket w = ws;
        if (w == null || !joined) return false;
        return w.send(ByteString.of(frame));
    }
}

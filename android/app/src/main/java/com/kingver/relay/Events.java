package com.kingver.relay;

import android.os.Handler;
import android.os.Looper;

import java.lang.ref.WeakReference;

/**
 * 服务 → 界面的单向事件通道。
 *
 * 同一个进程、同一个 Activity，用静态监听比广播轻得多：笔画批次最高能到每秒几十次，
 * 走 broadcast 每次都要跨 Binder 序列化，堆起来会明显拖慢画笔。
 */
public final class Events {

    public interface Listener {
        /** 一批绘制指令（每条 7 个 int） */
        void onStrokes(int[] flat);

        /** level: 0=普通 1=成功 2=警告 3=错误 */
        void onMessage(int level, String text);

        /** 链路状态变化 */
        void onLink(LinkState state);
    }

    /** 界面上要展示的一台设备 */
    public static final class DevInfo {
        public String addr = "";
        public String name = "";
        public int mtu;
        public boolean connected;
    }

    public static final class LinkState {
        public boolean ble;
        public boolean cloud;
        /** 已连上的设备数 / 已登记的设备总数 */
        public int deviceCount;
        public int deviceTotal;
        /** 每台设备一行，界面自己渲染「连接 / 断开」按钮 */
        public java.util.List<DevInfo> devices = new java.util.ArrayList<>();
        public int mtu;
        public int peers;
        public long upPackets;
        public long downPackets;
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static WeakReference<Listener> listener = new WeakReference<>(null);

    /** Activity 是否在前台——决定要不要弹系统通知 */
    private static volatile boolean uiVisible = false;

    private Events() {}

    public static void bind(Listener l) {
        listener = new WeakReference<>(l);
        uiVisible = true;
    }

    public static void unbind() {
        listener = new WeakReference<>(null);
        uiVisible = false;
    }

    public static boolean isUiVisible() {
        return uiVisible;
    }

    public static void strokes(int[] flat) {
        Listener l = listener.get();
        if (l == null) return;
        MAIN.post(() -> {
            Listener cur = listener.get();
            if (cur != null) cur.onStrokes(flat);
        });
    }

    public static void message(int level, String text) {
        Listener l = listener.get();
        if (l == null) return;
        MAIN.post(() -> {
            Listener cur = listener.get();
            if (cur != null) cur.onMessage(level, text);
        });
    }

    public static void link(LinkState s) {
        Listener l = listener.get();
        if (l == null) return;
        MAIN.post(() -> {
            Listener cur = listener.get();
            if (cur != null) cur.onLink(s);
        });
    }
}

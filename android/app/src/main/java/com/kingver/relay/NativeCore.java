package com.kingver.relay;

/**
 * Rust 核心的 JNI 门面。
 *
 * 干活的都在 Rust 里（android/relay-core）：分帧、报文重组、协议解析、RGB565 转色、
 * 画布历史、统计。Java 这边只负责搬运字节和画像素——因为蓝牙和通知本来就是 Android API，
 * 用 Rust 绕一圈反而要写更多 JNI 胶水。
 *
 * handle 的生命周期必须 create/destroy 配对：Rust 侧持有 callback 的 GlobalRef，
 * 只 create 不 destroy 会让 Activity/Service 泄漏。
 */
public final class NativeCore {

    static {
        System.loadLibrary("relay_core");
    }

    /** Rust 回调进来。注意：这些方法**不在主线程**，要自己切回去。 */
    public interface Callback {
        /** 有帧要发往服务器 */
        void onOutUp(byte[] frame);

        /** 有帧要写进蓝牙 */
        void onOutDown(byte[] frame);

        /** 一批绘制指令，每条 7 个 int：cmd, x0, y0, x1, y1, argb, thickness */
        void onStrokes(int[] flat);

        /** 文本通知 */
        void onNotice(int kind, String text);
    }

    public static final int NOTICE_PEER_JOIN = 1;
    public static final int NOTICE_PEER_LEAVE = 2;

    private NativeCore() {}

    public static native long nativeCreate(Callback cb);

    public static native void nativeDestroy(long handle);

    /**
     * @param show 是否把这批笔画推给界面。一台手机连多块板时，同一条报文会喂给每个
     *             引擎（各自画布要全，才能给自己那块板补画面），但界面只该画一次。
     */
    public static native void nativeFeedBle(long handle, byte[] data, int len, int mtu, boolean show);

    /** 同上，但走「下行」方向：服务器或本机另一块板发来的。 */
    public static native void nativeFeedCloud(long handle, byte[] data, int len, int mtu, boolean show);

    public static native int[] nativeSnapshot(long handle);

    /**
     * 把画布导出成一串「按目标 MTU 分好组的帧」，用来喂给另一个引擎。
     *
     * 一台手机连多块板时，后连上的那块需要先看到之前已经画的内容——把先连上那台
     * 引擎的画布导出，喂进新引擎的「下行」侧，它就会带着完整历史去给自己那块板补画面。
     * 画布为空时返回长度为 0 的数组。
     */
    public static native byte[][] nativeSnapshotFrames(long handle, int mtu);

    public static native long[] nativeStats(long handle);

    public static native void nativeClear(long handle);

    public static native void nativeResetLinks(long handle);

    /**
     * 把本机画布整屏推给设备（SYNC_CLEAR + 逐条 SYNC_DATA）。
     * 返回写下去的报文条数，0 表示画布是空的、什么都没发。
     */
    public static native int nativeResync(long handle, int mtu);

    /**
     * 标记「当前画布已经交给这台设备了」。
     * 设备连上后会连发几次 REQ_SYNC（怕第一条在订阅前被丢），同一份画布不必重推。
     * 走快照拷贝路径（从别的板拿画面）时调这个，避免紧接着的 REQ_SYNC 又推一遍。
     */
    public static native void nativeMarkSynced(long handle);

    /** 画布上有多少条笔画，0 表示空的。 */
    public static native int nativeCanvasLen(long handle);

    public static native void nativeNotice(long handle, int kind, String text);
}

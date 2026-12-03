package com.kingver.relay;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/**
 * 实时画面。把设备 320x240 的画板「投」到手机上。
 *
 * 实现方式是位图累积：画笔指令画进一张离屏 Bitmap，onDraw 只做一次缩放拷贝。
 * 不用每帧重放全部历史——同步时一次能来上千条线段，重放会直接把帧率打到个位数。
 */
public class CanvasView extends View {

    /** 设备屏幕逻辑尺寸，和设备端 TFT 一致 */
    public static final int W = 320;
    public static final int H = 240;

    private Bitmap bmp;
    private Canvas bmpCanvas;
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bg = new Paint();
    private final Paint grid = new Paint();
    private final Paint hint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF dst = new RectF();
    private final android.graphics.Path clipPath = new android.graphics.Path();
    private int strokes = 0;

    /** 画布底色：设备的屏幕是黑的，这里用一点暖莓调，和粉色界面挨着不刺眼 */
    private static final int C_BG = 0xFF221419;
    private static final int C_GRID = 0xFF3A2731;
    private static final int C_HINT = 0xFFC6A2AF;
    private static final int C_BORDER = 0xFFFFD8E5;

    public CanvasView(Context c) { this(c, null); }

    public CanvasView(Context c, AttributeSet a) {
        super(c, a);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);

        bg.setColor(C_BG);

        grid.setColor(C_GRID);
        grid.setStrokeWidth(1f);

        hint.setColor(C_HINT);
        hint.setTextSize(13f);
        hint.setTextAlign(Paint.Align.CENTER);

        border.setStyle(Paint.Style.STROKE);
        border.setStrokeWidth(1.5f);
        border.setColor(C_BORDER);

        ensureBitmap();
    }

    private void ensureBitmap() {
        if (bmp != null) return;
        bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        bmpCanvas = new Canvas(bmp);
        bmpCanvas.drawColor(C_BG);
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        int h = Math.round(w * (float) H / W);
        int hMode = MeasureSpec.getMode(hSpec);
        if (hMode == MeasureSpec.AT_MOST) {
            h = Math.min(h, MeasureSpec.getSize(hSpec));
            w = Math.round(h * (float) W / H);
        }
        setMeasuredDimension(w, h);
    }

    /** 追加绘制指令（不重放历史） */
    public void apply(int[] flat) {
        if (flat == null || flat.length < 7) return;
        ensureBitmap();
        for (int i = 0; i + 6 < flat.length; i += 7) {
            int cmd = flat[i];
            if (cmd == 2 || cmd == 6) {          // CLEAR / SYNC_CLEAR
                bmpCanvas.drawColor(C_BG);
                strokes = 0;
                continue;
            }
            float x0 = flat[i + 1], y0 = flat[i + 2], x1 = flat[i + 3], y1 = flat[i + 4];
            stroke.setColor(flat[i + 5]);
            stroke.setStrokeWidth(Math.max(1f, flat[i + 6]));
            // 单点（x0==x1 且 y0==y1）用 drawPoint 会因 cap 不生效而消失，补一个小线段
            if (x0 == x1 && y0 == y1) {
                bmpCanvas.drawPoint(x0, y0, stroke);
            } else {
                bmpCanvas.drawLine(x0, y0, x1, y1, stroke);
            }
            strokes++;
        }
        invalidate();
    }

    /** 用完整历史重建（横竖屏切换 / 重进界面） */
    public void replay(int[] flat) {
        ensureBitmap();
        bmpCanvas.drawColor(C_BG);
        strokes = 0;
        apply(flat);
    }

    public void clear() {
        ensureBitmap();
        bmpCanvas.drawColor(C_BG);
        strokes = 0;
        invalidate();
    }

    public int strokeCount() { return strokes; }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        float scale = getWidth() / (float) W;
        dst.set(0, 0, getWidth(), getHeight());

        // 画布整体走圆角，和外面的白色卡片是一个语言。
        // 不裁的话四个直角会顶在粉色描边上，显得很硬。
        float r = 14f * getResources().getDisplayMetrics().density;
        clipPath.reset();
        clipPath.addRoundRect(dst, r, r, android.graphics.Path.Direction.CW);

        canvas.save();
        canvas.clipPath(clipPath);

        // 背景 + 网格（只在没有画面时画，有笔迹时保持干净）
        canvas.drawColor(C_BG);
        if (strokes == 0) {
            for (int x = 0; x <= W; x += 40) {
                canvas.drawLine(x * scale, 0, x * scale, getHeight(), grid);
            }
            for (int y = 0; y <= H; y += 40) {
                canvas.drawLine(0, y * scale, getWidth(), y * scale, grid);
            }
            canvas.drawText("等待画面…", getWidth() / 2f, getHeight() / 2f, hint);
        } else {
            canvas.drawBitmap(bmp, null, dst, null);
        }

        canvas.restore();

        // 边框画在裁剪外面，圆角才不会被削掉一半
        canvas.drawPath(clipPath, border);
    }
}

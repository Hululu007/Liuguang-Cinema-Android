package cn.liuguang.cinema.player;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.View;
import androidx.media3.common.Player;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** A deterministic lane map. Seeking rebuilds the visible time range, not the layout. */
public final class DanmakuView extends View {
    private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private List<TimedText.Cue> input = Collections.emptyList();
    private final ArrayList<TimedText.Cue> accepted = new ArrayList<>();
    private final ArrayList<Float> widths = new ArrayList<>();
    private final ArrayList<Integer> lanes = new ArrayList<>();
    private Player player;
    private long offset;
    private float row;
    private int opacity = 230;
    private final Player.Listener events = new Player.Listener() {
        @Override public void onEvents(Player sender, Player.Events events) { invalidate(); }
    };
    public DanmakuView(Context context) {
        super(context);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        brush.setShadowLayer(3, 1, 1, Color.BLACK);
    }

    public void configure(Player source, List<TimedText.Cue> cues, android.graphics.Typeface font, float sp, int alpha, long delay) {
        if (player != source) {
            if (player != null) player.removeListener(events);
            player = source;
            if (player != null && isAttachedToWindow()) player.addListener(events);
        }
        opacity = alpha;
        offset = delay;
        float size = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, sp, getResources().getDisplayMetrics());
        if (input != cues || brush.getTextSize() != size || brush.getTypeface() != font) {
            brush.setTypeface(font);
            brush.setTextSize(size);
            row = size * 1.32f;
            input = cues;
            layoutCues();
        }
        invalidate();
    }
    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (player != null) player.addListener(events);
    }
    @Override protected void onDetachedFromWindow() {
        if (player != null) player.removeListener(events);
        super.onDetachedFromWindow();
    }
    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) { layoutCues(); }

    private void layoutCues() {
        accepted.clear(); widths.clear(); lanes.clear();
        if (getWidth() <= 0 || row <= 0) return;
        int rows = Math.max(1, Math.min(18, (int)(getHeight() * .56f / row)));
        long[] available = new long[rows];
        long[] leaving = new long[rows];
        for (TimedText.Cue cue : input) {
            float width = brush.measureText(cue.text);
            long leading = (long)(8000L * getWidth() / (getWidth() + width));
            for (int i = 0; i < rows; i++) {
                if (available[i] <= cue.start && leaving[i] <= cue.start + leading) {
                    accepted.add(cue); widths.add(width); lanes.add(i);
                    available[i] = cue.start + 8200L - leading;
                    leaving[i] = cue.end + 160L;
                    break;
                }
            }
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        if (player == null || accepted.isEmpty()) return;
        long time = player.getCurrentPosition() - offset;
        int last = TimedText.indexAt(accepted, time);
        for (int i = last; i >= 0; i--) {
            TimedText.Cue cue = accepted.get(i);
            if (time >= cue.end) break;
            float progress = (time - cue.start) / 8000f;
            float x = getWidth() - progress * (getWidth() + widths.get(i));
            brush.setColor(cue.color); brush.setAlpha(opacity);
            canvas.drawText(cue.text, x, (lanes.get(i) + 1) * row, brush);
        }
        if (player.isPlaying() && isShown()) postInvalidateOnAnimation();
    }
}

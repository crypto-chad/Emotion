package org.telegram.emotion;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.util.LruCache;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.widget.OverScroller;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;

import java.util.Collections;
import java.util.HashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The film strip under the video on the trim screen. It shows at most {@link #MAX_SELECTION_MS} of
 * the video at a time, so a few seconds stay easy to select in a long video: drag the ends to
 * change the selection, drag anywhere else to move through the video.
 */
@SuppressLint("ViewConstructor")
final class EmotionTrimView extends View {

    static final long MAX_SELECTION_MS = 15 * 1000;
    static final long MIN_SELECTION_MS = 500;

    private static final int DRAG_NONE = 0;
    private static final int DRAG_START = 1;
    private static final int DRAG_END = 2;
    private static final int DRAG_STRIP = 3;

    interface Delegate {
        /** The selection changed; previewMs is the moment of the video worth showing for it. */
        void onSelectionChanged(long previewMs);
        void onDragStarted();
        void onDragFinished();
    }

    private final Delegate delegate;
    private final long durationMs;
    private final long windowMs;
    private long offsetMs;
    private long startMs;
    private long endMs;
    private long playMs = -1;

    private int drag = DRAG_NONE;
    private float lastX;
    /** Movement smaller than a millisecond, kept so slow drags aren't lost to rounding. */
    private float leftoverMs;
    private VelocityTracker velocityTracker;
    private final OverScroller scroller;
    private int lastFlingX;

    private final Paint framePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint emptyPaint = new Paint();
    private final Paint dimPaint = new Paint();
    private final Paint selectionPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gripPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint playPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect source = new Rect();
    private final RectF target = new RectF();

    private final MediaMetadataRetriever retriever = new MediaMetadataRetriever();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final LruCache<Integer, Bitmap> frames = new LruCache<>(60);
    private final HashSet<Integer> requested = new HashSet<>();
    private volatile int firstVisible;
    private volatile int lastVisible;
    private volatile boolean released;

    EmotionTrimView(Context context, String path, long durationMs, long startMs, long endMs, Delegate delegate) {
        super(context);
        this.delegate = delegate;
        this.durationMs = durationMs;
        this.windowMs = Math.min(durationMs, MAX_SELECTION_MS);
        this.startMs = startMs;
        this.endMs = endMs;
        // Start with the selection in the middle where there is room for that.
        offsetMs = clamp((startMs + endMs - windowMs) / 2, 0, durationMs - windowMs);
        scroller = new OverScroller(context);
        emptyPaint.setColor(0xff2a2a2a);
        dimPaint.setColor(0x99000000);
        selectionPaint.setColor(0xffffffff);
        gripPaint.setColor(0xff000000);
        playPaint.setColor(0xffffffff);
        executor.execute(() -> {
            try {
                retriever.setDataSource(path);
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
    }

    long getStartMs() {
        return startMs;
    }

    long getEndMs() {
        return endMs;
    }

    boolean isDragging() {
        return drag != DRAG_NONE || !scroller.isFinished();
    }

    void setPlayPosition(long positionMs) {
        playMs = positionMs;
        invalidate();
    }

    void release() {
        released = true;
        executor.execute(() -> {
            try {
                retriever.release();
            } catch (Exception ignore) {
            }
        });
        executor.shutdown();
    }

    // --- Geometry ---

    private float stripLeft() {
        return dp(28);
    }

    private float stripWidth() {
        return Math.max(1, getWidth() - dp(56));
    }

    private float xOf(long ms) {
        return stripLeft() + (ms - offsetMs) / (float) windowMs * stripWidth();
    }

    private static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    // --- Touch ---

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (Build.VERSION.SDK_INT >= 29) {
            // Dragging an end near the screen edge shouldn't trigger the system's back gesture.
            setSystemGestureExclusionRects(Collections.singletonList(new Rect(0, 0, right - left, bottom - top)));
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        float x = event.getX();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                getParent().requestDisallowInterceptTouchEvent(true);
                boolean wasMoving = isDragging();
                scroller.forceFinished(true);
                float toStart = Math.abs(x - (xOf(startMs) - dp(7)));
                float toEnd = Math.abs(x - (xOf(endMs) + dp(7)));
                float reach = dp(24);
                if (toStart <= reach && toStart <= toEnd) {
                    drag = DRAG_START;
                } else if (toEnd <= reach) {
                    drag = DRAG_END;
                } else {
                    drag = DRAG_STRIP;
                }
                lastX = x;
                leftoverMs = 0;
                velocityTracker = VelocityTracker.obtain();
                velocityTracker.addMovement(event);
                if (!wasMoving) {
                    delegate.onDragStarted();
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (drag == DRAG_NONE) {
                    return false;
                }
                velocityTracker.addMovement(event);
                moveBy(x - lastX);
                lastX = x;
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (drag == DRAG_NONE) {
                    return false;
                }
                boolean fling = false;
                if (drag == DRAG_STRIP && durationMs > windowMs && event.getActionMasked() == MotionEvent.ACTION_UP) {
                    velocityTracker.computeCurrentVelocity(1000);
                    float velocity = velocityTracker.getXVelocity();
                    if (Math.abs(velocity) > dp(200)) {
                        lastFlingX = 0;
                        scroller.fling(0, 0, (int) velocity, 0, Integer.MIN_VALUE, Integer.MAX_VALUE, 0, 0);
                        fling = true;
                        postInvalidateOnAnimation();
                    }
                }
                velocityTracker.recycle();
                velocityTracker = null;
                drag = DRAG_NONE;
                if (!fling) {
                    delegate.onDragFinished();
                }
                return true;
            }
        }
        return false;
    }

    @Override
    public void computeScroll() {
        if (scroller.isFinished()) {
            return;
        }
        boolean running = scroller.computeScrollOffset();
        int x = scroller.getCurrX();
        boolean moved = moveStrip(x - lastFlingX);
        lastFlingX = x;
        if (running && moved) {
            postInvalidateOnAnimation();
        } else {
            scroller.forceFinished(true);
            delegate.onDragFinished();
        }
    }

    private long toMs(float dx) {
        float exact = dx / stripWidth() * windowMs + leftoverMs;
        long whole = (long) exact;
        leftoverMs = exact - whole;
        return whole;
    }

    private void moveBy(float dx) {
        if (drag == DRAG_STRIP) {
            moveStrip(dx);
            return;
        }
        long delta = toMs(dx);
        if (drag == DRAG_START) {
            startMs = clamp(startMs + delta, offsetMs, endMs - MIN_SELECTION_MS);
            delegate.onSelectionChanged(startMs);
        } else {
            endMs = clamp(endMs + delta, startMs + MIN_SELECTION_MS, offsetMs + windowMs);
            delegate.onSelectionChanged(endMs);
        }
        invalidate();
    }

    /** Moves the video under the selection, which stays where it is on the screen. False at the end of the video. */
    private boolean moveStrip(float dx) {
        long wanted = offsetMs - toMs(dx);
        long next = clamp(wanted, 0, durationMs - windowMs);
        long delta = next - offsetMs;
        if (delta != 0) {
            offsetMs = next;
            startMs += delta;
            endMs += delta;
            delegate.onSelectionChanged(startMs);
            invalidate();
        }
        return next == wanted;
    }

    // --- Drawing ---

    @Override
    protected void onDraw(Canvas canvas) {
        float top = dp(4);
        float bottom = getHeight() - dp(4);
        float cell = bottom - top;
        float left = stripLeft();
        float right = left + stripWidth();
        float cellMs = cell / stripWidth() * windowMs;

        canvas.drawRect(0, top, getWidth(), bottom, emptyPaint);
        // Frames beyond the window are drawn too, up to the edges of the screen.
        int first = Math.max(0, (int) Math.floor((offsetMs - left / stripWidth() * windowMs) / cellMs));
        int last = (int) Math.min(Math.ceil(durationMs / cellMs) - 1, Math.floor((offsetMs + windowMs + left / stripWidth() * windowMs) / cellMs));
        firstVisible = first;
        lastVisible = last;
        for (int i = first; i <= last; i++) {
            float x = left + (i * cellMs - offsetMs) / windowMs * stripWidth();
            Bitmap frame = frames.get(i);
            if (frame == null) {
                requestFrame(i, (long) (i * cellMs), (int) cell);
                continue;
            }
            int side = Math.min(frame.getWidth(), frame.getHeight());
            source.set((frame.getWidth() - side) / 2, (frame.getHeight() - side) / 2, (frame.getWidth() + side) / 2, (frame.getHeight() + side) / 2);
            target.set(x, top, x + cell, bottom);
            canvas.drawBitmap(frame, source, target, framePaint);
        }
        // Nothing before the start or after the end of the video.
        float videoStart = xOf(0);
        float videoEnd = xOf(durationMs);
        framePaint.setColor(0xff000000);
        if (videoStart > 0) {
            canvas.drawRect(0, top, videoStart, bottom, framePaint);
        }
        if (videoEnd < getWidth()) {
            canvas.drawRect(videoEnd, top, getWidth(), bottom, framePaint);
        }

        float startX = xOf(startMs);
        float endX = xOf(endMs);
        canvas.drawRect(0, top, startX, bottom, dimPaint);
        canvas.drawRect(endX, top, getWidth(), bottom, dimPaint);

        float handle = dp(14);
        float border = dp(3);
        target.set(startX - handle, 0, startX, getHeight());
        canvas.drawRoundRect(target, dp(5), dp(5), selectionPaint);
        target.set(endX, 0, endX + handle, getHeight());
        canvas.drawRoundRect(target, dp(5), dp(5), selectionPaint);
        canvas.drawRect(startX - dp(5), 0, endX + dp(5), border, selectionPaint);
        canvas.drawRect(startX - dp(5), getHeight() - border, endX + dp(5), getHeight(), selectionPaint);
        canvas.drawRect(startX - dp(5), 0, startX, getHeight(), selectionPaint);
        canvas.drawRect(endX, 0, endX + dp(5), getHeight(), selectionPaint);
        float middle = getHeight() / 2f;
        target.set(startX - dp(8), middle - dp(8), startX - dp(6), middle + dp(8));
        canvas.drawRoundRect(target, dp(1), dp(1), gripPaint);
        target.set(endX + dp(6), middle - dp(8), endX + dp(8), middle + dp(8));
        canvas.drawRoundRect(target, dp(1), dp(1), gripPaint);

        if (!isDragging() && playMs >= startMs && playMs <= endMs) {
            float playX = xOf(playMs);
            target.set(playX - dp(1), border, playX + dp(1), getHeight() - border);
            canvas.drawRoundRect(target, dp(1), dp(1), playPaint);
        }
    }

    private void requestFrame(int index, long timeMs, int cell) {
        if (released || !requested.add(index)) {
            return;
        }
        executor.execute(() -> {
            Bitmap frame = null;
            boolean skipped = released || index < firstVisible - 2 || index > lastVisible + 2;
            if (!skipped) {
                try {
                    if (Build.VERSION.SDK_INT >= 27) {
                        frame = retriever.getScaledFrameAtTime(timeMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, cell * 2, cell * 2);
                    } else {
                        Bitmap full = retriever.getFrameAtTime(timeMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                        if (full != null) {
                            float scale = Math.min(1f, cell * 2f / Math.max(full.getWidth(), full.getHeight()));
                            frame = Bitmap.createScaledBitmap(full, Math.max(1, Math.round(full.getWidth() * scale)), Math.max(1, Math.round(full.getHeight() * scale)), true);
                        }
                    }
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
            Bitmap result = frame;
            AndroidUtilities.runOnUIThread(() -> {
                if (result != null) {
                    frames.put(index, result);
                }
                // A frame that couldn't be read isn't asked for again; one that was skipped or
                // later drops out of the cache is.
                if (skipped || result != null) {
                    requested.remove(index);
                }
                if (!released) {
                    invalidate();
                }
            });
        });
    }
}

package me.vwave.remote;

/**
 * Paces pointer travel into moves the TV applies in full. Measured on webOS 26: a single move is
 * cut off beyond {@link #MAX_STEP} units per axis, and of moves arriving together only one counts.
 * Sent as they come, fast swipes would travel less than slow ones.
 */
final class PointerMotion implements Runnable {
    static final int MAX_STEP = 15;
    static final long GAP_MS = 3;

    interface Sink {
        void move(int dx, int dy);
        void click();
    }

    private final HeldKey.Scheduler scheduler;
    private final Sink sink;
    private int x, y, clicks;
    private boolean scheduled;

    PointerMotion(HeldKey.Scheduler scheduler, Sink sink) {
        this.scheduler = scheduler;
        this.sink = sink;
    }

    void move(int dx, int dy) {
        x += dx;
        y += dy;
        if (!scheduled) run();
    }

    /** Clicks where the travel requested so far ends, not wherever the pointer is on the way there. */
    void click() {
        if (x == 0 && y == 0) sink.click();
        else clicks++;
    }

    void clear() {
        x = y = clicks = 0;
        scheduled = false;
        scheduler.remove(this);
    }

    @Override public void run() {
        scheduled = false;
        if (x == 0 && y == 0) return;
        int steps = (Math.max(Math.abs(x), Math.abs(y)) + MAX_STEP - 1) / MAX_STEP;
        int dx = Math.round((float) x / steps), dy = Math.round((float) y / steps);
        x -= dx;
        y -= dy;
        scheduled = true;
        scheduler.post(this, GAP_MS);
        sink.move(dx, dy);
        if (x == 0 && y == 0) {
            for (; clicks > 0; clicks--) sink.click();
        }
    }
}

package me.vwave.remote;

import java.util.ArrayList;
import java.util.List;

/** Deterministic pointer pacing tests; no Android device, TV, or wall-clock sleeps needed. */
public final class PointerMotionTest {
    private static final class Tv implements HeldKey.Scheduler, PointerMotion.Sink {
        long time, due, lastMove = -1000;
        Runnable pending;
        int x, y, moves;
        final List<String> clicks = new ArrayList<>();
        public long now() { return time; }
        public void post(Runnable task, long delay) {
            check(pending == null, "at most one queued step");
            pending = task;
            due = time + delay;
        }
        public void remove(Runnable task) { if (pending == task) pending = null; }
        public void move(int dx, int dy) {
            check(dx != 0 || dy != 0, "no empty moves");
            check(Math.abs(dx) <= PointerMotion.MAX_STEP && Math.abs(dy) <= PointerMotion.MAX_STEP, "steps stay under the TV's cap");
            check(time - lastMove >= PointerMotion.GAP_MS, "moves never arrive together");
            lastMove = time;
            x += dx;
            y += dy;
            moves++;
        }
        public void click() { clicks.add(x + "," + y); }
        void until(long end) {
            while (pending != null && due <= end) {
                time = due;
                Runnable task = pending;
                pending = null;
                task.run();
            }
            time = end;
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        Tv tv = new Tv();
        PointerMotion motion = new PointerMotion(tv, tv);
        motion.move(3, -2);
        check(tv.x == 3 && tv.y == -2 && tv.moves == 1, "a small move goes out at once, whole");

        tv.until(100);
        motion.move(165, -40);
        check(tv.moves == 2, "a large move starts at once");
        tv.until(106);
        check(tv.x - 3 == 45 && Math.abs(tv.y + 2 + 45 * 40 / 165.0) <= 2, "a split move keeps its direction");
        tv.until(200);
        check(tv.x == 168 && tv.y == -42, "a large move arrives in full");

        for (int i = 0; i < 20; i++) motion.move(1, 1); // A burst within one frame.
        tv.until(300);
        check(tv.x == 188 && tv.y == -22, "bursts lose nothing");

        motion.click();
        check(tv.clicks.equals(List.of("188,-22")), "a resting pointer clicks at once");
        motion.move(-100, 0);
        motion.click();
        check(tv.clicks.size() == 1, "a click waits for the travel before it");
        tv.until(400);
        check(tv.clicks.equals(List.of("188,-22", "88,-22")), "then clicks once, where the travel ends");

        motion.move(100, 0);
        motion.click();
        int sent = tv.moves;
        motion.clear();
        tv.until(500);
        check(tv.moves == sent && tv.clicks.size() == 2 && tv.pending == null, "closing the pointer drops the rest");
        motion.move(5, 0);
        check(tv.moves == sent + 1, "and the next move starts afresh");

        System.out.println("PASS: step cap, spacing, direction, full travel, click order, clearing");
    }
}

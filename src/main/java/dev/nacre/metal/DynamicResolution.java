package dev.nacre.metal;

/** Change one resolution step at a time, then measure whether reducing pixel cost helped. */
final class DynamicResolution {
    private static final int[] levels = {100,85,70,60};
    private static final long SECOND = 1_000_000_000L;
    private int step, samples, settling;
    private long start, total, retry, backoff = 30;
    private double trial;

    int percent() { return levels[step]; }
    void reset() {
        pause();
        step = 0;
        retry = 0;
        backoff = 30;
    }

    void pause() {
        total = 0;
        samples = 0;
        start = 0;
        trial = 0;
        settling = 5;
    }

    void submit(long ns) {
        if (settling > 0 || ns <= 0) return;
        total += ns;
    }

    void advance(long now, int target) {
        if (settling > 0) {
            --settling;
            return;
        }
        if (start == 0) start = now;
        ++samples;
        if (now - start < 2 * SECOND) return;
        double elapsed = (double)(now - start) / samples;
        double work = (double)total / samples;
        start = now;
        samples = 0;
        total = 0;
        if (work <= 0 || now < retry) return;

        double budget = (double)SECOND / target;
        int next = step;
        if (trial > 0 && work >= trial * .95 && elapsed > budget * 1.02) {
            next--;
            retry = now + backoff * SECOND;
            backoff = Math.min(300, backoff * 2);
        } else if (elapsed > budget * 1.02 && work > budget * .9 && step + 1 < levels.length) {
            next++;
        } else if (step > 0) {
            double ratio = (double)levels[step - 1] / percent();
            if (work * ratio * ratio < budget * .9) next--;
        }
        trial = 0;
        if (next == step) return;
        if (next > step) trial = work;
        if (retry <= now) retry = now + 3 * SECOND;
        settling = 5;
        start = 0;
        step = next;
    }
}

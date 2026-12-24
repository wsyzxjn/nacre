#pragma once

// Gradual changes need no new image in every frame. Redraw them for every refresh of a 60 Hz display and move the last
// one along in between.
struct Cadence {
    static constexpr float period = 1.f / 60.f, relief = 0.006f;
    double now = 0; // in seconds, by the wall or the game clock, whichever has advanced further
    float interval = 1.f, average = 1.f, clock = 0;
    uint64_t stamp = 0;
    uint turns = 1; // how many frames may share the shading of one image

    void tick(float time) {
        uint64_t next = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
        interval = std::max({float(next - stamp) * 1.e-9f, std::abs(time - clock), 1.e-3f});
        now += interval;
        clock = time;
        stamp = next;
        average = std::max(interval, average) > 4.f * std::min(interval, average) ? interval : average + 0.1f * (interval - average);
        // A tile may miss its turn when the number changes, so keep it from flickering. Another tenth of the time keeps the
        // rates of common displays away from the limits.
        auto most = [&](float slack) {
            uint best = 1;
            for (uint count : {2u, 3u, 4u, 6u, 8u}) if (float(count - 1) + slack <= 1.1f * period / average) best = count;
            return best;
        };
        if (turns > most(-0.15f) || turns < most(0.15f)) turns = most(0.f);
    }

    // Leave a frame that already carries other periodic work.
    bool due(double last, bool busy, float life = period) const { return now - last >= life + (busy ? relief : 0.f); }
};

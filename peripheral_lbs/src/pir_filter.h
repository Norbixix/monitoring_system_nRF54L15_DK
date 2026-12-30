#ifndef PIR_FILTER_H
#define PIR_FILTER_H
#include <stdbool.h>
#include <stdint.h>

#define PIR_STABLE_MS 2000U

/* Baseline and reconnect requests must also wait for idle. */
static inline bool pir_should_capture(bool initial, uint8_t state)
{
    (void)initial;
    return state == 0;
}
struct pir_filter {
    uint32_t edge_ms;
    uint8_t raw;
    uint8_t accepted;
};

static inline void pir_filter_init(struct pir_filter *filter, uint8_t raw, uint32_t now)
{
    *filter = (struct pir_filter){.edge_ms = now, .raw = raw != 0, .accepted = 0};
}

static inline bool pir_filter_edge(struct pir_filter *filter, uint8_t raw, uint32_t now)
{
    raw = raw != 0;
    if (filter->raw == raw) { return false; }
    filter->raw = raw;
    filter->edge_ms = now;
    return true;
}

/* Returning to the already accepted level is not a new event. */
static inline bool pir_filter_accept(struct pir_filter *filter, uint32_t now, int actual)
{
    if (actual < 0 || filter->raw != (actual != 0) || filter->raw == filter->accepted ||
        (uint32_t)(now - filter->edge_ms) < PIR_STABLE_MS) { return false; }
    filter->accepted = filter->raw;
    return true;
}

static inline bool pir_filter_capture_current(const struct pir_filter *filter,
                                              uint8_t pir, uint32_t edge_ms,
                                              uint32_t now, int actual)
{
    return actual >= 0 && pir == (actual != 0) && pir == filter->raw &&
        pir == filter->accepted && edge_ms == filter->edge_ms &&
        (uint32_t)(now - edge_ms) >= PIR_STABLE_MS;
}
/* Emit the first stable level once, including an initially quiet PIR. */
static inline bool pir_filter_event(struct pir_filter *filter, bool *reported,
                                    uint32_t now, int actual)
{
    bool changed = pir_filter_accept(filter, now, actual);
    bool initial = !*reported && pir_filter_capture_current(filter, 0,
        filter->edge_ms, now, actual);
    if (!changed && !initial) { return false; }
    *reported = true;
    return true;
}
#endif

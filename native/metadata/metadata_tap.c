#include "metadata_tap.h"

bool np_metadata_tap_init(np_metadata_tap_t *tap)
{
    if (tap == NULL) return false;
    np_metadata_queue_init(&tap->queue);
    atomic_init(&tap->observe_calls, 0u);
    atomic_init(&tap->parse_rejected, 0u);
    atomic_init(&tap->queue_accepted, 0u);
    tap->ready = np_metadata_queue_is_lock_free(&tap->queue);
    return tap->ready;
}

bool np_metadata_tap_observe(np_metadata_tap_t *tap,
                             const np_packet_reader_t *reader,
                             const np_local_address_t *local_addresses,
                             size_t local_address_count)
{
    np_packet_metadata_t record;
    if (tap == NULL || !tap->ready) return false;
    atomic_fetch_add_explicit(&tap->observe_calls, 1u, memory_order_relaxed);
    if (!np_parse_packet_metadata_reader(reader, local_addresses,
                                         local_address_count, &record)) {
        atomic_fetch_add_explicit(&tap->parse_rejected, 1u, memory_order_relaxed);
        return false;
    }
    if (!np_metadata_queue_push(&tap->queue, &record)) return false;
    atomic_fetch_add_explicit(&tap->queue_accepted, 1u, memory_order_relaxed);
    return true;
}

bool np_metadata_tap_poll(np_metadata_tap_t *tap, np_packet_metadata_t *record)
{
    if (tap == NULL || !tap->ready) return false;
    return np_metadata_queue_pop(&tap->queue, record);
}

uint32_t np_metadata_tap_dropped(const np_metadata_tap_t *tap)
{
    return (tap == NULL || !tap->ready) ? 0u : np_metadata_queue_dropped(&tap->queue);
}
uint64_t np_metadata_tap_observe_calls(const np_metadata_tap_t *tap)
{
    return tap ? atomic_load_explicit(&tap->observe_calls, memory_order_relaxed) : 0u;
}
uint64_t np_metadata_tap_parse_rejected(const np_metadata_tap_t *tap)
{
    return tap ? atomic_load_explicit(&tap->parse_rejected, memory_order_relaxed) : 0u;
}
uint64_t np_metadata_tap_queue_accepted(const np_metadata_tap_t *tap)
{
    return tap ? atomic_load_explicit(&tap->queue_accepted, memory_order_relaxed) : 0u;
}

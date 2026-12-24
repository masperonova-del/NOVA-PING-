#ifndef NOVA_METADATA_TAP_H
#define NOVA_METADATA_TAP_H

#include "packet_metadata.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    np_metadata_queue_t queue;
    bool ready;
    _Atomic uint64_t observe_calls;
    _Atomic uint64_t parse_rejected;
    _Atomic uint64_t queue_accepted;
} np_metadata_tap_t;

bool np_metadata_tap_init(np_metadata_tap_t *tap);
bool np_metadata_tap_observe(np_metadata_tap_t *tap,
                             const np_packet_reader_t *reader,
                             const np_local_address_t *local_addresses,
                             size_t local_address_count);
bool np_metadata_tap_poll(np_metadata_tap_t *tap,
                          np_packet_metadata_t *record);
uint32_t np_metadata_tap_dropped(const np_metadata_tap_t *tap);
uint64_t np_metadata_tap_observe_calls(const np_metadata_tap_t *tap);
uint64_t np_metadata_tap_parse_rejected(const np_metadata_tap_t *tap);
uint64_t np_metadata_tap_queue_accepted(const np_metadata_tap_t *tap);

#ifdef __cplusplus
}
#endif

#endif

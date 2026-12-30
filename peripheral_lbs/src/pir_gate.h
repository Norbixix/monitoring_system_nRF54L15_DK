#ifndef PIR_GATE_H
#define PIR_GATE_H
#include <stdbool.h>
#include <stdint.h>

/* Reject queued captures superseded by any later raw GPIO edge. */
bool pir_capture_allowed(uint8_t pir, uint32_t edge_ms);
void pir_request_snapshot(void);
#endif

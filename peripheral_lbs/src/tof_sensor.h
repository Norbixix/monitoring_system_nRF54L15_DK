#ifndef TOF_SENSOR_H
#define TOF_SENSOR_H

#include <stdint.h>
#include <stdbool.h>

void tof_sensor_start(void);
/* Queue an already qualified PIR transition; false if the queue is full. */
bool tof_sensor_request(uint8_t pir, uint32_t edge_ms, uint32_t event_id);

#endif

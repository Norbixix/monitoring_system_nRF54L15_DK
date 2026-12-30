#ifndef CAMERA_BLE_H
#define CAMERA_BLE_H
#include <stdint.h>
void camera_start(void);
void camera_request(uint8_t pir, uint32_t edge_ms, uint32_t event_id);
#endif

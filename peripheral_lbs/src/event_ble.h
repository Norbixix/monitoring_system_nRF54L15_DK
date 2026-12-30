#ifndef EVENT_BLE_H
#define EVENT_BLE_H
#include <stdbool.h>
#include <stdint.h>

/* 0=pending, 1=captured, 2=failed, 3=skipped. ID 0 is a metadata-only boot marker. */
void event_ble_init(void (*wake_main)(void));
uint32_t event_begin(uint8_t pir, bool capture);
void event_result(uint32_t id, bool camera, int error);
bool event_ble_process(void);
#endif

#ifndef TOF_BLE_H
#define TOF_BLE_H

#include "tof_report.h"

void tof_ble_init(void (*wake_main)(void));
void tof_ble_publish(const struct tof_report *report);
/* Called by main; true means a subscribed notification needs a retry. */
bool tof_ble_process(void);
void tof_ble_disconnected(void);

#endif

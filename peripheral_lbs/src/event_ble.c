#include <errno.h>
#include <string.h>
#include <zephyr/kernel.h>
#include <zephyr/random/random.h>
#include <zephyr/bluetooth/gatt.h>
#include <zephyr/sys/byteorder.h>
#include "event_ble.h"
#include "pir_gate.h"

#define EVENT_UUID(id) BT_UUID_DECLARE_128(BT_UUID_128_ENCODE(id, 0x4f23, 0x4c91, 0x9d25, 0x4f4d50495201))
#define SLOTS 8
#define RECORD_SIZE 20
K_MUTEX_DEFINE(event_lock);
static uint8_t boot_id[16];
static uint8_t records[SLOTS][RECORD_SIZE];
static uint8_t read_snapshot[SLOTS * RECORD_SIZE];
static uint32_t revisions[SLOTS];
static bool used[SLOTS], dirty[SLOTS];
static uint32_t next_id;
static size_t read_size;
static void (*wake)(void);

static ssize_t read_boot(struct bt_conn *conn, const struct bt_gatt_attr *attr,
                         void *buf, uint16_t len, uint16_t offset)
{
    return bt_gatt_attr_read(conn, attr, buf, len, offset, boot_id, sizeof(boot_id));
}

static ssize_t read_events(struct bt_conn *conn, const struct bt_gatt_attr *attr,
                           void *buf, uint16_t len, uint16_t offset)
{
    k_mutex_lock(&event_lock, K_FOREVER);
    if (!offset) {
        read_size = 0;
        for (size_t i = 0; i < SLOTS; i++) {
            if (used[i]) {
                memcpy(read_snapshot + read_size, records[i], RECORD_SIZE);
                read_size += RECORD_SIZE;
            }
        }
    }
    ssize_t result = bt_gatt_attr_read(conn, attr, buf, len, offset, read_snapshot, read_size);
    k_mutex_unlock(&event_lock);
    return result;
}

static void subscribed(const struct bt_gatt_attr *attr, uint16_t value)
{
    ARG_UNUSED(attr);
    k_mutex_lock(&event_lock, K_FOREVER);
    for (size_t i = 0; i < SLOTS; i++) {
        dirty[i] = used[i] && value == BT_GATT_CCC_NOTIFY;
        revisions[i]++;
    }
    k_mutex_unlock(&event_lock);
    if (wake) { wake(); }
}

static ssize_t request_snapshot(struct bt_conn *conn, const struct bt_gatt_attr *attr,
                               const void *buf, uint16_t len, uint16_t offset, uint8_t flags)
{
    ARG_UNUSED(conn); ARG_UNUSED(attr);
    if (offset || len != 1 || *(const uint8_t *)buf != 1 || flags) {
        return BT_GATT_ERR(BT_ATT_ERR_VALUE_NOT_ALLOWED);
    }
    pir_request_snapshot();
    return len;
}

BT_GATT_SERVICE_DEFINE(event_service,
    BT_GATT_PRIMARY_SERVICE(EVENT_UUID(0x6a7e1300)),
    BT_GATT_CHARACTERISTIC(EVENT_UUID(0x6a7e1301), BT_GATT_CHRC_READ,
        BT_GATT_PERM_READ, read_boot, NULL, NULL),
    BT_GATT_CHARACTERISTIC(EVENT_UUID(0x6a7e1302), BT_GATT_CHRC_READ | BT_GATT_CHRC_NOTIFY,
        BT_GATT_PERM_READ, read_events, NULL, NULL),
    BT_GATT_CCC(subscribed, BT_GATT_PERM_READ | BT_GATT_PERM_WRITE),
    BT_GATT_CHARACTERISTIC(EVENT_UUID(0x6a7e1303), BT_GATT_CHRC_WRITE,
        BT_GATT_PERM_WRITE, NULL, request_snapshot, NULL),
    BT_GATT_CUD("Write 01 for fresh idle JPEG and ToF", BT_GATT_PERM_READ)
);

static void create_record(uint32_t id, uint8_t pir, bool capture)
{
    size_t slot = id % SLOTS;
    uint8_t *r = records[slot];
    memset(r, 0, RECORD_SIZE);
    r[0] = 1;
    r[1] = pir;
    r[2] = r[3] = capture ? 0 : 3;
    sys_put_le32(id, r + 4);
    sys_put_le64(k_uptime_get(), r + 8);
    used[slot] = dirty[slot] = true;
    revisions[slot]++;
}

void event_ble_init(void (*wake_main)(void))
{
    wake = wake_main;
    sys_rand_get(boot_id, sizeof(boot_id));
    create_record(0, 0, false);
}

uint32_t event_begin(uint8_t pir, bool capture)
{
    k_mutex_lock(&event_lock, K_FOREVER);
    uint32_t id = ++next_id;
    create_record(id, pir, capture);
    k_mutex_unlock(&event_lock);
    if (wake) { wake(); }
    return id;
}

void event_result(uint32_t id, bool camera, int error)
{
    size_t slot = id % SLOTS;
    k_mutex_lock(&event_lock, K_FOREVER);
    if (used[slot] && sys_get_le32(records[slot] + 4) == id) {
        records[slot][camera ? 3 : 2] = error == -ECANCELED ? 3 : (error ? 2 : 1);
        sys_put_le16((uint16_t)error, records[slot] + (camera ? 18 : 16));
        dirty[slot] = true;
        revisions[slot]++;
    }
    k_mutex_unlock(&event_lock);
    if (wake) { wake(); }
}

static void send_records(struct bt_conn *conn, void *context)
{
    bool *retry = context;
    if (!bt_gatt_is_subscribed(conn, &event_service.attrs[4], BT_GATT_CCC_NOTIFY)) { return; }
    for (size_t i = 0; i < SLOTS; i++) {
        uint8_t record[RECORD_SIZE];
        k_mutex_lock(&event_lock, K_FOREVER);
        bool send = dirty[i];
        uint32_t version = revisions[i];
        memcpy(record, records[i], RECORD_SIZE);
        k_mutex_unlock(&event_lock);
        if (!send) { continue; }
        int err = bt_gatt_notify(conn, &event_service.attrs[4], record, sizeof(record));
        k_mutex_lock(&event_lock, K_FOREVER);
        if (!err && revisions[i] == version) { dirty[i] = false; }
        *retry |= dirty[i];
        k_mutex_unlock(&event_lock);
    }
}

bool event_ble_process(void)
{
    bool retry = false;
    bt_conn_foreach(BT_CONN_TYPE_LE, send_records, &retry);
    return retry;
}

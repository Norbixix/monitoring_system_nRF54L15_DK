#include <errno.h>
#include <stdio.h>
#include <zephyr/kernel.h>
#include <zephyr/bluetooth/conn.h>
#include <zephyr/bluetooth/gatt.h>
#include <zephyr/sys/atomic.h>
#include <zephyr/sys/byteorder.h>
#include <zephyr/sys/crc.h>
#include <zephyr/sys/printk.h>
#include "camera_ble.h"
#include "mega_camera.h"
#include "pir_gate.h"
#include "event_ble.h"

#define CAM_UUID(id) BT_UUID_DECLARE_128(BT_UUID_128_ENCODE(id, 0x4f23, 0x4c91, 0x9d25, 0x4f4d50495201))
struct event { uint32_t edge_ms; uint32_t id; uint8_t pir; bool resend; };
K_MSGQ_DEFINE(camera_events, sizeof(struct event), 4, 4);
K_SEM_DEFINE(camera_ready, 0, 1);
K_MUTEX_DEFINE(status_lock);
static atomic_t dropped;
static uint8_t jpeg[CAMERA_MAX_JPEG];
static size_t jpeg_size;
static uint32_t sequence;
static char status_text[180] = "Camera: waiting for PIR change";

static ssize_t read_status(struct bt_conn *conn, const struct bt_gatt_attr *attr,
                          void *buf, uint16_t len, uint16_t offset)
{
    k_mutex_lock(&status_lock, K_FOREVER);
    ssize_t result = bt_gatt_attr_read(conn, attr, buf, len, offset,
                                     status_text, strlen(status_text));
    k_mutex_unlock(&status_lock);
    return result;
}

static void subscribed(const struct bt_gatt_attr *attr, uint16_t value)
{
    ARG_UNUSED(attr);
    ARG_UNUSED(value);
}

static ssize_t request_resend(struct bt_conn *conn, const struct bt_gatt_attr *attr,
                             const void *buf, uint16_t len, uint16_t offset, uint8_t flags)
{
    ARG_UNUSED(conn); ARG_UNUSED(attr);
    if (offset || len != 1 || *(const uint8_t *)buf != 1 || flags) {
        return BT_GATT_ERR(BT_ATT_ERR_VALUE_NOT_ALLOWED);
    }
    struct event event = {.resend = true};
    return k_msgq_put(&camera_events, &event, K_NO_WAIT) ?
        BT_GATT_ERR(BT_ATT_ERR_INSUFFICIENT_RESOURCES) : len;
}

BT_GATT_SERVICE_DEFINE(camera_service,
    BT_GATT_PRIMARY_SERVICE(CAM_UUID(0x6a7e1200)),
    BT_GATT_CHARACTERISTIC(CAM_UUID(0x6a7e1201), BT_GATT_CHRC_READ,
        BT_GATT_PERM_READ, read_status, NULL, NULL),
    BT_GATT_CUD("JPEG capture/transfer status", BT_GATT_PERM_READ),
    BT_GATT_CHARACTERISTIC(CAM_UUID(0x6a7e1202), BT_GATT_CHRC_NOTIFY,
        BT_GATT_PERM_NONE, NULL, NULL, NULL),
    BT_GATT_CCC(subscribed, BT_GATT_PERM_READ | BT_GATT_PERM_WRITE),
    BT_GATT_CUD("JPEG chunks (binary)", BT_GATT_PERM_READ),
    BT_GATT_CHARACTERISTIC(CAM_UUID(0x6a7e1203), BT_GATT_CHRC_WRITE,
        BT_GATT_PERM_WRITE, NULL, request_resend, NULL),
    BT_GATT_CUD("Write 01 to resend cached JPEG", BT_GATT_PERM_READ)
);

static void set_status(const char *phase, int error, const struct event *event)
{
    k_mutex_lock(&status_lock, K_FOREVER);
    snprintf(status_text, sizeof(status_text),
        "JPEG #%u %s error=%d PIR=%u edge_ms=%u size=%u 320x320 dropped=%u",
        sequence, phase, error, event->pir, event->edge_ms, (unsigned)jpeg_size,
        (unsigned)atomic_get(&dropped));
    printk("%s\n", status_text);
    k_mutex_unlock(&status_lock);
}

static void find_receiver(struct bt_conn *conn, void *data)
{
    struct bt_conn **receiver = data;
    if (!*receiver && bt_gatt_is_subscribed(conn, &camera_service.attrs[5], BT_GATT_CCC_NOTIFY)) {
        *receiver = bt_conn_ref(conn);
    }
}

static int send_packet(struct bt_conn *conn, uint8_t *packet, size_t size, int64_t deadline)
{
    for (;;) {
        if (!bt_gatt_is_subscribed(conn, &camera_service.attrs[5], BT_GATT_CCC_NOTIFY)) {
            return -ENOTCONN;
        }
        int err = bt_gatt_notify(conn, &camera_service.attrs[5], packet, size);
        if (!err) { k_msleep(5); return 0; }
        if (err != -ENOMEM && err != -ENOBUFS && err != -EAGAIN) { return err; }
        if (k_uptime_get() >= deadline) { return -ETIMEDOUT; }
        k_msleep(10);
    }
}

static int transmit(void)
{
    struct bt_conn *conn = NULL;
    bt_conn_foreach(BT_CONN_TYPE_LE, find_receiver, &conn);
    if (!conn) { return -ENOTCONN; }
    uint16_t mtu = bt_gatt_get_mtu(conn);
    int err = mtu < 23 ? -EMSGSIZE : 0;
    /* GATT attribute values are limited to 512 bytes, even with ATT MTU 517. */
    uint8_t packet[512] = {0x4a};
    printk("JPEG transfer: ATT MTU=%u max_chunk=%u\n", mtu,
        (unsigned)MIN((size_t)mtu - 16, sizeof(packet) - 13));
    sys_put_le32(sequence, packet + 1);
    sys_put_le32(jpeg_size, packet + 5);
    int64_t deadline = k_uptime_get() + 60000;
    for (size_t offset = 0; !err && offset < jpeg_size;) {
        if (k_uptime_get() >= deadline) { err = -ETIMEDOUT; break; }
        size_t count = MIN(jpeg_size - offset, MIN((size_t)mtu - 16, sizeof(packet) - 13));
        sys_put_le32(offset, packet + 9);
        memcpy(packet + 13, jpeg + offset, count);
        err = send_packet(conn, packet, count + 13, deadline);
        offset += count;
    }
    if (!err) {
        sys_put_le32(jpeg_size, packet + 9);
        sys_put_le32(crc32_ieee(jpeg, jpeg_size), packet + 13);
        err = send_packet(conn, packet, 17, deadline);
    }
    bt_conn_unref(conn);
    return err;
}

void camera_request(uint8_t pir, uint32_t edge_ms, uint32_t event_id)
{
    struct event event = {.pir = pir, .edge_ms = edge_ms, .id = event_id};
    if (k_msgq_put(&camera_events, &event, K_NO_WAIT)) {
        atomic_inc(&dropped); event_result(event_id, true, -ENOSPC);
    }
}

static bool capture_allowed(void *context)
{
    const struct event *event = context;
    return pir_capture_allowed(event->pir, event->edge_ms);
}

void camera_start(void) { k_sem_give(&camera_ready); }

static void worker(void *a, void *b, void *c)
{
    ARG_UNUSED(a); ARG_UNUSED(b); ARG_UNUSED(c);
    struct event cached_event = {0};
    k_sem_take(&camera_ready, K_FOREVER);
    int idle_err = mega_sleep();
    if (idle_err) { printk("Arducam startup sleep failed: %d\n", idle_err); }
    for (;;) {
        struct event event;
        k_msgq_get(&camera_events, &event, K_FOREVER);
        if (!event.resend) {
            if (!capture_allowed(&event)) { event_result(event.id, true, -ECANCELED); continue; }
            cached_event = event;
            sequence = event.id;
            jpeg_size = 0;
            set_status("capturing", 0, &event);
            int err = mega_capture_guarded(jpeg, sizeof(jpeg), &jpeg_size, capture_allowed, &event);
            event_result(event.id, true, err);
            if (err == -ECANCELED) { set_status("cancelled", err, &event); continue; }
            if (err) { set_status("capture_failed", err, &event); continue; }
        }
        if (!jpeg_size) { continue; }
        set_status("sending", 0, &cached_event);
        int err = transmit();
        set_status(err == -ENOTCONN ? "cached" : (err ? "transfer_failed" : "sent"), err, &cached_event);
    }
}
K_THREAD_DEFINE(camera_worker, 4096, worker, NULL, NULL, NULL, 8, 0, 0);

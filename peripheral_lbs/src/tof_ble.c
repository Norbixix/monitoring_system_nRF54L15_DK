#include <errno.h>
#include <string.h>
#include <zephyr/kernel.h>
#include <zephyr/bluetooth/gatt.h>
#include <zephyr/sys/atomic.h>

#include "tof_ble.h"

#define TOF_UUID(id) BT_UUID_DECLARE_128( \
	BT_UUID_128_ENCODE(id, 0x4f23, 0x4c91, 0x9d25, 0x4f4d50495201))

K_MUTEX_DEFINE(text_lock);
static struct tof_text latest = {
	.full = "ToF starting; waiting for first frame.\n",
	.part = {"ToF starting...\n", "ToF starting...\n"},
};
/* One connection, three independent Read/Read Blob snapshots. */
static struct tof_text reading;
static char diagnostics[TOF_DIAGNOSTIC_SIZE] = "ToF starting...\n";
static char reading_diagnostics[TOF_DIAGNOSTIC_SIZE];
static uint32_t generation;
static atomic_t pending;
static void (*wake)(void);

static ssize_t read_text(struct bt_conn *conn, const struct bt_gatt_attr *attr,
			 void *buf, uint16_t len, uint16_t offset)
{
	size_t index = (uintptr_t)attr->user_data;
	char *snapshot = index == 3 ? reading_diagnostics :
		(index == 0 ? reading.full : reading.part[index - 1]);
	const char *current = index == 3 ? diagnostics :
		(index == 0 ? latest.full : latest.part[index - 1]);
	size_t capacity = index == 3 ? sizeof(reading_diagnostics) :
		(index == 0 ? sizeof(reading.full) : sizeof(reading.part[0]));
	ssize_t result;

	k_mutex_lock(&text_lock, K_FOREVER);
	/* Freeze at offset zero so a new frame cannot tear a multi-packet read. */
	if (offset == 0) {
		memcpy(snapshot, current, capacity);
	}
	result = bt_gatt_attr_read(conn, attr, buf, len, offset, snapshot, strlen(snapshot));
	k_mutex_unlock(&text_lock);
	return result;
}

static void schedule_parts(void)
{
	k_mutex_lock(&text_lock, K_FOREVER);
	++generation;
	atomic_set(&pending, 3);
	k_mutex_unlock(&text_lock);
	if (wake) {
		wake();
	}
}

static void ccc_changed(const struct bt_gatt_attr *attr, uint16_t value)
{
	ARG_UNUSED(attr);
	ARG_UNUSED(value);
}

BT_GATT_SERVICE_DEFINE(tof_service,
	BT_GATT_PRIMARY_SERVICE(TOF_UUID(0x6a7e1100)),
	BT_GATT_CHARACTERISTIC(TOF_UUID(0x6a7e1101), BT_GATT_CHRC_READ,
		BT_GATT_PERM_READ, read_text, NULL, (void *)0),
	BT_GATT_CUD("ToF full 8x8 (UTF-8, mm)", BT_GATT_PERM_READ),
	BT_GATT_CHARACTERISTIC(TOF_UUID(0x6a7e1102), BT_GATT_CHRC_READ | BT_GATT_CHRC_NOTIFY,
		BT_GATT_PERM_READ, read_text, NULL, (void *)1),
	BT_GATT_CCC(ccc_changed, BT_GATT_PERM_READ | BT_GATT_PERM_WRITE),
	BT_GATT_CUD("ToF rows 1-4 (UTF-8, mm)", BT_GATT_PERM_READ),
	BT_GATT_CHARACTERISTIC(TOF_UUID(0x6a7e1103), BT_GATT_CHRC_READ | BT_GATT_CHRC_NOTIFY,
		BT_GATT_PERM_READ, read_text, NULL, (void *)2),
	BT_GATT_CCC(ccc_changed, BT_GATT_PERM_READ | BT_GATT_PERM_WRITE),
	BT_GATT_CUD("ToF rows 5-8 (UTF-8, mm)", BT_GATT_PERM_READ),
	BT_GATT_CHARACTERISTIC(TOF_UUID(0x6a7e1104), BT_GATT_CHRC_READ,
		BT_GATT_PERM_READ, read_text, NULL, (void *)3),
	BT_GATT_CUD("ToF diagnostics (UTF-8)", BT_GATT_PERM_READ),
);

static void mtu_updated(struct bt_conn *conn, uint16_t tx, uint16_t rx)
{
	ARG_UNUSED(conn);
	ARG_UNUSED(tx);
	ARG_UNUSED(rx);
	/* MTU negotiation is not a request to replay the previous measurement. */
}

static struct bt_gatt_cb gatt_callbacks = {
	.att_mtu_updated = mtu_updated,
};

void tof_ble_init(void (*wake_main)(void))
{
	wake = wake_main;
	bt_gatt_cb_register(&gatt_callbacks);
}

void tof_ble_publish(const struct tof_report *report)
{
	struct tof_text formatted;

	tof_format(report, &formatted);
	k_mutex_lock(&text_lock, K_FOREVER);
	latest = formatted;
	tof_format_diagnostics(report, diagnostics, sizeof(diagnostics));
	k_mutex_unlock(&text_lock);
	schedule_parts();
}

struct send_context {
	bool found;
	bool retry;
};

static void send_parts(struct bt_conn *conn, void *data)
{
	struct send_context *ctx = data;
	struct bt_conn_info info;
	struct tof_text snapshot;
	uint32_t version;
	const struct bt_gatt_attr *attributes[] = {&tof_service.attrs[5], &tof_service.attrs[9]};

	if (bt_conn_get_info(conn, &info) || info.state != BT_CONN_STATE_CONNECTED) {
		return;
	}
	ctx->found = true;
	k_mutex_lock(&text_lock, K_FOREVER);
	snapshot = latest;
	version = generation;
	k_mutex_unlock(&text_lock);

	for (size_t half = 0; half < 2; ++half) {
		int err = 0;

		if (!atomic_test_bit(&pending, half)) {
			continue;
		}
		if (bt_gatt_is_subscribed(conn, attributes[half], BT_GATT_CCC_NOTIFY)) {
			const char *payload;
			size_t length = tof_notify_payload(snapshot.part[half], bt_gatt_get_mtu(conn),
						   &payload);
			err = length ? bt_gatt_notify(conn, attributes[half], payload, length) : -EMSGSIZE;
		}
		if (err) {
			ctx->retry = true;
		} else {
			k_mutex_lock(&text_lock, K_FOREVER);
			/* A newer frame published during notify still needs to be transmitted. */
			if (version == generation) {
				atomic_clear_bit(&pending, half);
			}
			k_mutex_unlock(&text_lock);
		}
	}
}

bool tof_ble_process(void)
{
	struct send_context ctx = {0};

	if (!atomic_get(&pending)) {
		return false;
	}
	bt_conn_foreach(BT_CONN_TYPE_LE, send_parts, &ctx);
	return ctx.found && (ctx.retry || atomic_get(&pending));
}

void tof_ble_disconnected(void)
{
	atomic_clear(&pending);
	k_mutex_lock(&text_lock, K_FOREVER);
	memset(&reading, 0, sizeof(reading));
	memset(reading_diagnostics, 0, sizeof(reading_diagnostics));
	k_mutex_unlock(&text_lock);
}

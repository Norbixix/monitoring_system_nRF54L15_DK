/*
 * Copyright (c) 2018 Nordic Semiconductor ASA
 *
 * SPDX-License-Identifier: LicenseRef-Nordic-5-Clause
 *
 * Adapted from Peripheral LBS for PIR-triggered ToF measurements.
 */

#include <errno.h>
#include <stdint.h>

#include <zephyr/kernel.h>
#include <zephyr/drivers/gpio.h>
#include <zephyr/bluetooth/bluetooth.h>
#include <zephyr/bluetooth/conn.h>
#include <zephyr/bluetooth/gatt.h>
#include <zephyr/bluetooth/hci.h>
#include <zephyr/bluetooth/uuid.h>
#include <zephyr/settings/settings.h>
#include <zephyr/sys/atomic.h>
#include <zephyr/sys/printk.h>
#include <zephyr/sys/util.h>

#include "tof_sensor.h"
#include "tof_ble.h"
#include "camera_ble.h"
#include "pir_filter.h"
#include "pir_gate.h"
#include "event_ble.h"

#define DEVICE_NAME CONFIG_BT_DEVICE_NAME
#define LED_BLINK_INTERVAL_MS 1000
#define NOTIFY_RETRY_INTERVAL_MS 100

#define PIR_SERVICE_UUID_VAL \
	BT_UUID_128_ENCODE(0x6a7e1000, 0x4f23, 0x4c91, 0x9d25, 0x4f4d50495201)
#define PIR_STATUS_UUID_VAL \
	BT_UUID_128_ENCODE(0x6a7e1001, 0x4f23, 0x4c91, 0x9d25, 0x4f4d50495201)

static const struct gpio_dt_spec pir = GPIO_DT_SPEC_GET(DT_PATH(zephyr_user), pir_gpios);
static const struct gpio_dt_spec led0 = GPIO_DT_SPEC_GET(DT_ALIAS(led0), gpios);
static const struct gpio_dt_spec led1 = GPIO_DT_SPEC_GET(DT_ALIAS(led1), gpios);
static struct gpio_callback pir_gpio_callback;
static struct k_work adv_work;
static struct k_spinlock pir_filter_lock;
static struct pir_filter filter;
static bool initial_level_reported;
static bool capture_level_allowed;
static bool snapshot_requested;
static void pir_stable_handler(struct k_work *work);
K_WORK_DELAYABLE_DEFINE(pir_stable_work, pir_stable_handler);

K_SEM_DEFINE(state_changed, 0, 1);
static atomic_t pir_state;
static atomic_t advertising;
static atomic_t phone_connected;
static atomic_t notifications_enabled;
static atomic_t force_report;
static atomic_t pir_gpio_errors;

static void wake_main(void)
{
	k_sem_give(&state_changed);
}

static ssize_t read_pir_status(struct bt_conn *conn, const struct bt_gatt_attr *attr,
			       void *buf, uint16_t len, uint16_t offset)
{
	uint8_t state = (uint8_t)atomic_get(&pir_state);

	return bt_gatt_attr_read(conn, attr, buf, len, offset, &state, sizeof(state));
}

static void pir_ccc_changed(const struct bt_gatt_attr *attr, uint16_t value)
{
	ARG_UNUSED(attr);
	atomic_set(&notifications_enabled, value == BT_GATT_CCC_NOTIFY);
	atomic_set(&force_report, 1);
	k_sem_give(&state_changed);
}

static const struct bt_gatt_cpf pir_format = {
	.format = 0x04, /* Bluetooth SIG uint8 format. */
	.exponent = 0,
	.unit = 0x2700, /* Unitless. */
	.name_space = 0x01,
	.description = 0,
};

BT_GATT_SERVICE_DEFINE(pir_service,
	BT_GATT_PRIMARY_SERVICE(BT_UUID_DECLARE_128(PIR_SERVICE_UUID_VAL)),
	BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(PIR_STATUS_UUID_VAL),
		BT_GATT_CHRC_READ | BT_GATT_CHRC_NOTIFY,
		BT_GATT_PERM_READ, read_pir_status, NULL, NULL),
	BT_GATT_CCC(pir_ccc_changed, BT_GATT_PERM_READ | BT_GATT_PERM_WRITE),
	BT_GATT_CUD("PIR status (0=idle, 1=motion)", BT_GATT_PERM_READ),
	BT_GATT_CPF(&pir_format),
);

static const struct bt_data ad[] = {
	BT_DATA_BYTES(BT_DATA_FLAGS, (BT_LE_AD_GENERAL | BT_LE_AD_NO_BREDR)),
	BT_DATA(BT_DATA_NAME_COMPLETE, DEVICE_NAME, sizeof(DEVICE_NAME) - 1),
};

static const struct bt_data sd[] = {
	BT_DATA_BYTES(BT_DATA_UUID128_ALL, PIR_SERVICE_UUID_VAL),
};

static void adv_work_handler(struct k_work *work)
{
	int err;

	ARG_UNUSED(work);
	err = bt_le_adv_start(BT_LE_ADV_CONN_FAST_2, ad, ARRAY_SIZE(ad), sd, ARRAY_SIZE(sd));
	if (err) {
		printk("Advertising failed to start (err %d)\n", err);
		return;
	}

	atomic_set(&advertising, 1);
	k_sem_give(&state_changed);
	printk("Advertising successfully started\n");
}

static void connected(struct bt_conn *conn, uint8_t err)
{
	ARG_UNUSED(conn);
	atomic_clear(&advertising);
	if (err) {
		printk("Connection failed (err 0x%02x)\n", err);
	} else {
		atomic_set(&phone_connected, 1);
		printk("Phone connected\n");
	}
	k_sem_give(&state_changed);
}

static void disconnected(struct bt_conn *conn, uint8_t reason)
{
	ARG_UNUSED(conn);
	atomic_clear(&phone_connected);
	atomic_clear(&notifications_enabled);
	tof_ble_disconnected();
	k_spinlock_key_t key = k_spin_lock(&pir_filter_lock);
	snapshot_requested = false;
	k_spin_unlock(&pir_filter_lock, key);
	k_sem_give(&state_changed);
	printk("Phone disconnected (reason 0x%02x)\n", reason);
}

static void recycled(void)
{
	k_work_submit(&adv_work);
}

#if defined(CONFIG_APP_BT_SECURITY_ENABLED)
static void security_changed(struct bt_conn *conn, bt_security_t level,
			     enum bt_security_err err)
{
	ARG_UNUSED(conn);
	printk("BLE security level %u (err %d)\n", level, err);
}

static void auth_passkey_display(struct bt_conn *conn, unsigned int passkey)
{
	ARG_UNUSED(conn);
	printk("Enter this passkey on the phone: %06u\n", passkey);
}

static void auth_cancel(struct bt_conn *conn)
{
	ARG_UNUSED(conn);
	printk("Pairing cancelled\n");
}

static const struct bt_conn_auth_cb auth_callbacks = {
	.passkey_display = auth_passkey_display,
	.cancel = auth_cancel,
};
#endif

BT_CONN_CB_DEFINE(conn_callbacks) = {
	.connected = connected,
	.disconnected = disconnected,
	.recycled = recycled,
#if defined(CONFIG_APP_BT_SECURITY_ENABLED)
	.security_changed = security_changed,
#endif
};

bool pir_capture_allowed(uint8_t state, uint32_t edge_ms)
{
	k_spinlock_key_t key = k_spin_lock(&pir_filter_lock);
	bool allowed = capture_level_allowed && pir_filter_capture_current(&filter, state, edge_ms,
		k_uptime_get_32(), gpio_pin_get_dt(&pir));
	k_spin_unlock(&pir_filter_lock, key);
	return allowed;
}

void pir_request_snapshot(void)
{
	k_spinlock_key_t key = k_spin_lock(&pir_filter_lock);
	snapshot_requested = true;
	uint32_t elapsed = k_uptime_get_32() - filter.edge_ms;
	uint32_t remaining = elapsed < PIR_STABLE_MS ? PIR_STABLE_MS - elapsed : 0;
	k_spin_unlock(&pir_filter_lock, key);
	k_work_reschedule(&pir_stable_work, K_MSEC(remaining));
}

static void pir_stable_handler(struct k_work *work)
{
	ARG_UNUSED(work);
	k_spinlock_key_t key = k_spin_lock(&pir_filter_lock);
	bool initial = !initial_level_reported;
	bool changed = pir_filter_event(&filter, &initial_level_reported,
		k_uptime_get_32(), gpio_pin_get_dt(&pir));
	uint8_t state = filter.accepted;
	uint32_t edge_ms = filter.edge_ms;
	bool refresh = snapshot_requested && pir_filter_capture_current(&filter, 0, edge_ms,
		k_uptime_get_32(), gpio_pin_get_dt(&pir));
	changed |= refresh;
	bool capture = pir_should_capture(initial, state);
	if (changed) {
		capture_level_allowed = capture;
		if (capture) { snapshot_requested = false; }
	}
	k_spin_unlock(&pir_filter_lock, key);
	if (!changed) { return; }
	atomic_set(&pir_state, state);
	atomic_set(&force_report, 1);
	uint32_t event_id = event_begin(state, capture);
	if (capture) {
		tof_sensor_request(state, edge_ms, event_id);
		camera_request(state, edge_ms, event_id);
	} /* High-state events contain status only, including at startup. */
	printk("PIR accepted: %u edge_ms=%u accepted_ms=%u\n", state, edge_ms, k_uptime_get_32());
	k_sem_give(&state_changed);
}

static void pir_edge(const struct device *port, struct gpio_callback *cb, uint32_t pins)
{
	ARG_UNUSED(port);
	ARG_UNUSED(cb);
	ARG_UNUSED(pins);
	int level = gpio_pin_get_dt(&pir);

	if (level < 0) {
		atomic_inc(&pir_gpio_errors);
	} else {
		k_spinlock_key_t key = k_spin_lock(&pir_filter_lock);
		bool changed = pir_filter_edge(&filter, level != 0, k_uptime_get_32());
		k_spin_unlock(&pir_filter_lock, key);
		if (changed) { k_work_reschedule(&pir_stable_work, K_MSEC(PIR_STABLE_MS)); }
	}
	k_sem_give(&state_changed);
}

static int init_gpio(void)
{
	int err;

	if (!gpio_is_ready_dt(&pir) || !gpio_is_ready_dt(&led0) ||
	    !gpio_is_ready_dt(&led1)) {
		return -ENODEV;
	}

	err = gpio_pin_configure_dt(&led0, GPIO_OUTPUT_INACTIVE);
	if (err) {
		return err;
	}
	err = gpio_pin_configure_dt(&led1, GPIO_OUTPUT_INACTIVE);
	if (err) {
		return err;
	}
	err = gpio_pin_configure_dt(&pir, GPIO_INPUT);
	if (err) {
		return err;
	}

	gpio_init_callback(&pir_gpio_callback, pir_edge, BIT(pir.pin));
	err = gpio_add_callback(pir.port, &pir_gpio_callback);
	if (err) {
		return err;
	}
	err = gpio_pin_get_dt(&pir);
	if (err < 0) {
		return err;
	}
	pir_filter_init(&filter, err != 0, k_uptime_get_32());
	atomic_set(&pir_state, 0);
	printk("PIR initial raw state: %d; accepted state: 0\n", err != 0);
	err = gpio_pin_interrupt_configure_dt(&pir, GPIO_INT_EDGE_BOTH);
	if (!err) { k_work_reschedule(&pir_stable_work, K_MSEC(PIR_STABLE_MS)); }
	return err;
}

int main(void)
{
	int64_t next_blink = 0;
	bool blink_on = false;
	bool notify_pending = false;
	int err;

	printk("Starting nRF54L15 PIR BLE monitor\n");
	tof_ble_init(wake_main);
	event_ble_init(wake_main);
	err = init_gpio();
	if (err) {
		printk("GPIO initialization failed (err %d)\n", err);
		return 0;
	}

#if defined(CONFIG_APP_BT_SECURITY_ENABLED)
	err = bt_conn_auth_cb_register(&auth_callbacks);
	if (err) {
		printk("Pairing callback registration failed (err %d)\n", err);
		return 0;
	}
#endif

	err = bt_enable(NULL);
	if (err) {
		printk("Bluetooth initialization failed (err %d)\n", err);
		return 0;
	}
	if (IS_ENABLED(CONFIG_SETTINGS)) {
		err = settings_load();
		if (err) {
			printk("Settings load failed (err %d)\n", err);
			return 0;
		}
	}
	printk("Bluetooth initialized\n");

	k_work_init(&adv_work, adv_work_handler);
	k_work_submit(&adv_work);
	tof_sensor_start();
	camera_start();

	for (;;) {
		int64_t wait_ms = -1;
		bool requested = atomic_set(&force_report, 0) != 0;
		uint8_t state = (uint8_t)atomic_get(&pir_state);
		int gpio_errors = atomic_set(&pir_gpio_errors, 0);

		if (gpio_errors) {
			printk("PIR GPIO read errors: %d\n", gpio_errors);
		}
		if (requested) {
			printk("PIR: %u\n", state);
		}
		notify_pending = notify_pending || requested;
		if (atomic_get(&phone_connected) &&
		    atomic_get(&notifications_enabled) && notify_pending) {
			err = bt_gatt_notify(NULL, &pir_service.attrs[2], &state, sizeof(state));
			if (!err) {
				notify_pending = false;
			} else {
				wait_ms = NOTIFY_RETRY_INTERVAL_MS;
			}
		}

		if (tof_ble_process()) {
			wait_ms = NOTIFY_RETRY_INTERVAL_MS;
		}
		if (event_ble_process()) { wait_ms = NOTIFY_RETRY_INTERVAL_MS; }
		gpio_pin_set_dt(&led1, atomic_get(&phone_connected) != 0);
		if (atomic_get(&advertising)) {
			int64_t now = k_uptime_get();

			if (now >= next_blink) {
				blink_on = !blink_on;
				gpio_pin_set_dt(&led0, blink_on);
				next_blink = now + LED_BLINK_INTERVAL_MS;
			}
			wait_ms = (wait_ms < 0) ? next_blink - now : MIN(wait_ms, next_blink - now);
		} else {
			gpio_pin_set_dt(&led0, 0);
			blink_on = false;
			next_blink = 0;
		}

		k_sem_take(&state_changed, (wait_ms < 0) ? K_FOREVER : K_MSEC(wait_ms));
	}
}

#include <errno.h>
#include <zephyr/kernel.h>
#include <zephyr/sys/atomic.h>
#include <zephyr/sys/printk.h>

#include "tof_sensor.h"
#include "tof_ble.h"
#include "vl53l5cx_api.h"
#include "pir_gate.h"
#include "event_ble.h"

K_SEM_DEFINE(sensor_started, 0, 1);
struct capture_event {
    uint32_t sequence;
    uint32_t edge_ms;
    uint8_t pir;
};
K_MSGQ_DEFINE(capture_queue, sizeof(struct capture_event), 8, 4);
static atomic_t dropped_events;
static bool initialized;
static const struct i2c_dt_spec tof_bus = I2C_DT_SPEC_GET(DT_NODELABEL(tof_sensor));
/* Large ULD buffers live in static RAM, not on the worker's stack. */
static VL53L5CX_Configuration sensor;
static VL53L5CX_ResultsData results;

static int check_status(const char *operation, uint8_t status)
{
    if (status || sensor.platform.last_error) {
        printk("ToF %s: ST=%u I2C=%d\n", operation, status, sensor.platform.last_error);
        return sensor.platform.last_error ? sensor.platform.last_error : -EIO;
    }
    return 0;
}

static int init_sensor(void)
{
    uint8_t alive = 0;
    int err;
    if (!i2c_is_ready_dt(&tof_bus)) {
        return -ENODEV;
    }
    memset(&sensor, 0, sizeof(sensor));
    sensor.platform.bus = &tof_bus;
    sensor.platform.address = tof_bus.addr << 1;
    err = check_status("probe", vl53l5cx_is_alive(&sensor, &alive));
    if (err || !alive) {
        return err ? err : -ENODEV;
    }
    err = check_status("wake before init", vl53l5cx_set_power_mode(
        &sensor, VL53L5CX_POWER_MODE_WAKEUP));
    if (err) { return err; }
    printk("ToF: loading ST firmware over I2C21 (0x29)\n");
    err = check_status("init", vl53l5cx_init(&sensor));
    if (!err) {
        err = check_status("8x8", vl53l5cx_set_resolution(&sensor, VL53L5CX_RESOLUTION_8X8));
    }
    if (!err) {
        err = check_status("frequency", vl53l5cx_set_ranging_frequency_hz(&sensor, 5));
    }
    if (!err) {
        err = check_status("autonomous", vl53l5cx_set_ranging_mode(
            &sensor, VL53L5CX_RANGING_MODE_AUTONOMOUS));
    }
    if (!err) {
        err = check_status("integration", vl53l5cx_set_integration_time_ms(&sensor, 10));
    }
    initialized = err == 0;
    return err;
}

bool tof_sensor_request(uint8_t pir, uint32_t edge_ms, uint32_t event_id)
{
    struct capture_event event = {
        .sequence = event_id,
        .edge_ms = edge_ms,
        .pir = pir != 0,
    };
    if (k_msgq_put(&capture_queue, &event, K_NO_WAIT)) {
        atomic_inc(&dropped_events);
        event_result(event_id, false, -ENOSPC);
        return false;
    }
    return true;
}

static bool capture_allowed(const struct capture_event *event)
{
    return pir_capture_allowed(event->pir, event->edge_ms);
}

void tof_sensor_start(void)
{
    k_sem_give(&sensor_started);
}

static int set_power(uint8_t mode)
{
    sensor.platform.last_error = 0;
    int err = check_status("power", vl53l5cx_set_power_mode(&sensor, mode));
    uint8_t actual = 0xff;
    if (!err) { err = check_status("power readback", vl53l5cx_get_power_mode(&sensor, &actual)); }
    if (!err && actual != mode) { err = -EIO; }
    if (err) { initialized = false; }
    printk("ToF %s: error=%d\n", mode == VL53L5CX_POWER_MODE_SLEEP ? "sleep" : "wake", err);
    return err;
}

static int capture_active(struct tof_report *report, const struct capture_event *event)
{
    int err = initialized ? 0 : init_sensor();
    unsigned frames_read = 0;
    if (err) {
        return err;
    }
    err = set_power(VL53L5CX_POWER_MODE_WAKEUP);
    if (err) { return err; }
    if (!capture_allowed(event)) { return -ECANCELED; }
    sensor.platform.last_error = 0;
    err = check_status("start", vl53l5cx_start_ranging(&sensor));
    report->packet_size = sensor.data_read_size;
    int64_t deadline = k_uptime_get() + 2000;
    while (!err) {
        if (!capture_allowed(event)) { err = -ECANCELED; break; }
        uint8_t ready = 0;
        err = check_status("ready", vl53l5cx_check_data_ready(&sensor, &ready));
        if (err) {
            break;
        }
        if (!ready) {
            if (k_uptime_get() >= deadline) {
                err = -ETIMEDOUT;
                break;
            }
            k_msleep(10);
            continue;
        }
        memset(&results, 0, sizeof(results));
        err = check_status("read", vl53l5cx_get_ranging_data(&sensor, &results));
        if (err) {
            break;
        }
        report->stream_count = sensor.streamcount;
        report->sample_ms = k_uptime_get_32();
        memcpy(report->distance_mm, results.distance_mm, sizeof(report->distance_mm));
        memcpy(report->targets, results.nb_target_detected, sizeof(report->targets));
        memcpy(report->status, results.target_status, sizeof(report->status));
        frames_read++;
        /* Preserve startup settling: skip the first frame, bound status-6 retries.
         * The final frame still contains ALL distances, without status filtering.
         */
        bool unchecked = false;
        for (size_t zone = 0; zone < TOF_ZONES; zone++) {
            unchecked |= report->targets[zone] > 0 && report->status[zone] == 6;
        }
        if ((frames_read >= 2 && !unchecked) || frames_read >= 4) {
            break;
        }
        if (k_uptime_get() >= deadline) {
            err = -ETIMEDOUT;
            break;
        }
    }
    sensor.platform.last_error = 0;
    int stop_err = check_status("stop", vl53l5cx_stop_ranging(&sensor));
    if (!err) {
        err = stop_err;
    }
    if (err) {
        initialized = false;
    }
    return err;
}

static int capture(struct tof_report *report, const struct capture_event *event)
{
    int err = capture_active(report, event);
    int sleep_err = sensor.platform.bus ? set_power(VL53L5CX_POWER_MODE_SLEEP) : -ENODEV;
    return err ? err : sleep_err;
}

static void sensor_thread(void *a, void *b, void *c)
{
    ARG_UNUSED(a);
    ARG_UNUSED(b);
    ARG_UNUSED(c);
    k_sem_take(&sensor_started, K_FOREVER);
    int idle_err = init_sensor();
    if (sensor.platform.bus) {
        int sleep_err = set_power(VL53L5CX_POWER_MODE_SLEEP);
        if (!idle_err) { idle_err = sleep_err; }
    }
    if (idle_err) { printk("ToF startup sleep failed: %d\n", idle_err); }
    for (;;) {
        struct capture_event event;
        struct tof_report report = {0};
        k_msgq_get(&capture_queue, &event, K_FOREVER);
        if (!capture_allowed(&event)) { event_result(event.sequence, false, -ECANCELED); continue; }
        report.sequence = event.sequence;
        report.edge_ms = event.edge_ms;
        report.pir = event.pir;
        report.error = capture(&report, &event);
        if (report.error && report.error != -ECANCELED && capture_allowed(&event)) {
            printk("ToF #%u: error=%d, retrying with sensor reinitialization\n",
                   event.sequence, report.error);
            initialized = false;
            report.error = capture(&report, &event);
        }
        if (report.error == -ECANCELED || !capture_allowed(&event)) {
            event_result(event.sequence, false, -ECANCELED); continue;
        }
        report.dropped_events = (uint32_t)atomic_get(&dropped_events);
        tof_ble_publish(&report);
        event_result(event.sequence, false, report.error);
        printk("ToF #%u PIR=%u error=%d dropped=%u valid=%u/64 (unfiltered map)\n",
               report.sequence, report.pir, report.error, report.dropped_events,
               tof_valid_count(&report));
    }
}

K_THREAD_DEFINE(tof_worker, 4096, sensor_thread, NULL, NULL, NULL, 7, 0, 0);

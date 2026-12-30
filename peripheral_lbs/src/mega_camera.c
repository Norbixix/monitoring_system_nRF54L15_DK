/*
 * Copyright (c) 2023 Arducam Technology Co., Ltd. <www.arducam.com>
 * SPDX-License-Identifier: Apache-2.0
 * SPI protocol adapted from ArduCAM/zephyr drivers/video/arducam_mega.c.
 * Snapshot-only port: explicit error propagation, bounded waits and FIFO reads.
 */
#include <errno.h>
#include <zephyr/kernel.h>
#include <zephyr/drivers/spi.h>
#include <zephyr/sys/printk.h>
#include "mega_camera.h"

static const struct spi_dt_spec bus = SPI_DT_SPEC_GET(DT_NODELABEL(camera),
    SPI_OP_MODE_MASTER | SPI_WORD_SET(8) | SPI_TRANSFER_MSB, 0);
static bool initialized;
static uint8_t sensor_id;
#define CAMERA_ADAPTATION_MS 200

static int write_reg(uint8_t reg, uint8_t value)
{
    uint8_t tx[] = {reg | 0x80, value};
    struct spi_buf b = {.buf = tx, .len = sizeof(tx)};
    struct spi_buf_set s = {.buffers = &b, .count = 1};
    return spi_write_dt(&bus, &s);
}

static int read_reg(uint8_t reg)
{
    uint8_t tx[] = {reg & 0x7f, 0, 0}, rx[3];
    struct spi_buf t = {.buf = tx, .len = 3}, r = {.buf = rx, .len = 3};
    struct spi_buf_set ts = {.buffers = &t, .count = 1}, rs = {.buffers = &r, .count = 1};
    int err = spi_transceive_dt(&bus, &ts, &rs);
    return err ? err : rx[2];
}

static int wait_state(uint8_t mask, uint8_t expected, int timeout_ms)
{
    int64_t end = k_uptime_get() + timeout_ms;
    int state = 0;
    do {
        state = read_reg(0x44);
        if (state < 0) { return state; }
        if (state != 0xff && (state & mask) == expected) { return 0; }
        k_msleep(5);
    } while (k_uptime_get() < end);
    printk("Arducam timeout: mask=%u expected=%u state=0x%x\n", mask, expected, state);
    return -ETIMEDOUT;
}

static int configure(uint8_t reg, uint8_t value)
{
    int err = wait_state(3, 2, 1000);
    if (!err) { err = write_reg(reg, value); }
    if (!err) { err = wait_state(3, 2, 1000); }
    return err;
}

static int initialize(void)
{
    if (!spi_is_ready_dt(&bus)) { return -ENODEV; }
    int detected = read_reg(0x40);
    if (detected < 0) { return detected; }
    if (detected != 0x82 && detected != 0x84) { return -ENODEV; }
    int err = detected == 0x82 ? write_reg(0x02, 0x05) : 0;
    if (!err) { err = write_reg(0x07, 0x40); }
    if (err) { return err; }
    k_msleep(1000);
    err = wait_state(3, 2, 1500);
    if (err) { return err; }
    int id = read_reg(0x40);
    printk("Arducam sensor ID: 0x%x\n", id);
    if (id < 0) { return id; }
    if (id != 0x82 && id != 0x84) { return -ENODEV; }
    sensor_id = id;
    err = configure(0x20, 1); /* JPEG */
    if (!err) { err = configure(0x21, 0x0c); } /* 320x320 */
    if (!err) { err = configure(0x2a, 1); } /* Default JPEG quality */
    /* Target address for the indirect sensor-register interface (Arducam SDK). */
    if (!err && sensor_id == 0x84) { err = configure(0x0a, 0x78); }
    initialized = err == 0;
    return err;
}

static int read_fifo(uint8_t *dest, size_t length, bool first)
{
    uint8_t command[] = {0x3c, 0};
    size_t prefix = first ? 2 : 1;
    struct spi_buf tx = {.buf = command, .len = prefix};
    struct spi_buf rx[] = {{.buf = NULL, .len = prefix}, {.buf = dest, .len = length}};
    struct spi_buf_set ts = {.buffers = &tx, .count = 1}, rs = {.buffers = rx, .count = 2};
    return spi_transceive_dt(&bus, &ts, &rs);
}

static int set_power(bool sleep)
{
    if (sensor_id == 0x84) {
        /* Arducam Mega SDK: SENSOR_3MP_2 uses indirect sensor writes, not
         * the 0x02 bridge sleep bit used by SENSOR_3MP_1 (0x82).
         */
        const uint16_t regs[] = {0x0028, 0x002a, 0x0f12};
        const uint16_t values[] = {0xd000, 0x107e, sleep ? 1 : 0};
        int err = 0;
        for (size_t i = 0; !err && i < 3; i++) {
            err = configure(0x0b, regs[i] >> 8);
            if (!err) { err = configure(0x0c, regs[i] & 0xff); }
            if (!err) { err = configure(0x0e, values[i] >> 8); }
            if (!err) { err = configure(0x0d, values[i] & 0xff); }
        }
        return err;
    }
    int err = write_reg(0x02, sleep ? 0x07 : 0x05);
    if (!err) {
        int power = read_reg(0x02);
        int expected = sleep ? 7 : 5;
        err = power < 0 ? power : ((power & 7) == expected && power != 0xff ? 0 : -EIO);
    }
    return err;
}

int mega_sleep(void)
{
    int err = initialized ? 0 : initialize();
    if (!err) { err = set_power(true); }
    if (err) { initialized = false; }
    printk("Arducam sleep: error=%d\n", err);
    return err;
}

static int capture_active(uint8_t *jpeg, size_t capacity, size_t *length,
                         bool (*allowed)(void *), void *context)
{
    *length = 0;
    int err = initialized ? 0 : initialize();
    if (!err) { err = set_power(false); }
    /* Restore the JPEG configuration after sensor standby on the 0x84 variant.
     * This conservative resume path includes the existing 1-second reset wait.
     */
    if (!err && sensor_id == 0x84) { err = initialize(); }
    if (!err) { err = wait_state(3, 2, 1500); }
    printk("Arducam wake: error=%d\n", err);
    if (!err) { k_msleep(CAMERA_ADAPTATION_MS); }
    if (!err && allowed && !allowed(context)) { return -ECANCELED; }
    if (!err) { err = write_reg(0x04, 1); } /* Clear FIFO */
    if (!err) { err = write_reg(0x04, 2); } /* Capture */
    if (!err) { err = wait_state(4, 4, 3000); }
    size_t size = 0;
    for (int i = 0; !err && i < 3; i++) {
        int value = read_reg(0x45 + i);
        if (value < 0) { err = value; }
        else { size |= (uint32_t)value << (8 * i); }
    }
    if (!err && (size < 4 || size > capacity)) { err = -EMSGSIZE; }
    for (size_t offset = 0; !err && offset < size;) {
        size_t count = MIN((size_t)256, size - offset);
        err = read_fifo(jpeg + offset, count, offset == 0);
        offset += count;
    }
    /* This module pads its FIFO output with zero bytes after JPEG EOI.
     * Strip only trailing zero padding; never scan past malformed image bytes.
     */
    size_t fifo_size = size;
    if (!err) {
        while (size > 4 && jpeg[size - 1] == 0) { --size; }
        printk("Arducam FIFO=%u JPEG=%u first=%02x%02x last=%02x%02x\n",
               (unsigned)fifo_size, (unsigned)size, jpeg[0], jpeg[1],
               jpeg[size - 2], jpeg[size - 1]);
    }
    if (!err && (jpeg[0] != 0xff || jpeg[1] != 0xd8 ||
                 jpeg[size - 2] != 0xff || jpeg[size - 1] != 0xd9)) {
        err = -EBADMSG;
    }
    if (err) { initialized = false; }
    else { *length = size; }
    return err;
}

int mega_capture_guarded(uint8_t *jpeg, size_t capacity, size_t *length,
                         bool (*allowed)(void *), void *context)
{
    int err = capture_active(jpeg, capacity, length, allowed, context);
    /* On capture errors initialize() resets any unfinished exposure before sleep.
     * The JPEG is already in MCU RAM, so BLE retries do not wake the camera.
     */
    int sleep_err = mega_sleep();
    if (!err) { err = sleep_err; }
    if (err) { *length = 0; }
    return err;
}

int mega_capture(uint8_t *jpeg, size_t capacity, size_t *length)
{
    return mega_capture_guarded(jpeg, capacity, length, NULL, NULL);
}

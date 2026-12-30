/* Zephyr adaptation of the platform interface required by ST's VL53L5CX ULD. */
#ifndef TOF_PLATFORM_H
#define TOF_PLATFORM_H

#include <stdint.h>
#include <string.h>
#include <zephyr/drivers/i2c.h>

typedef struct {
	const struct i2c_dt_spec *bus;
	uint16_t address; /* ST convention: 8-bit address, 0x52 == Zephyr 0x29. */
	int last_error;
} VL53L5CX_Platform;

/* Only distance, target count and validity are needed for the matrix. */
#define VL53L5CX_NB_TARGET_PER_ZONE 1U
#define VL53L5CX_DISABLE_AMBIENT_PER_SPAD
#define VL53L5CX_DISABLE_NB_SPADS_ENABLED
#define VL53L5CX_DISABLE_SIGNAL_PER_SPAD
#define VL53L5CX_DISABLE_RANGE_SIGMA_MM
#define VL53L5CX_DISABLE_REFLECTANCE_PERCENT
#define VL53L5CX_DISABLE_MOTION_INDICATOR
#define SWAP_UINT16(x) (x)
#define SWAP_UINT32(x) (x)

uint8_t RdByte(VL53L5CX_Platform *p, uint16_t reg, uint8_t *value);
uint8_t WrByte(VL53L5CX_Platform *p, uint16_t reg, uint8_t value);
uint8_t RdMulti(VL53L5CX_Platform *p, uint16_t reg, uint8_t *data, uint32_t size);
uint8_t WrMulti(VL53L5CX_Platform *p, uint16_t reg, uint8_t *data, uint32_t size);
void SwapBuffer(uint8_t *buffer, uint16_t size);
uint8_t WaitMs(VL53L5CX_Platform *p, uint32_t ms);

#endif

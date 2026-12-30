#include "platform.h"

#include <zephyr/kernel.h>
#include <zephyr/sys/byteorder.h>
#include <zephyr/sys/util.h>

#define I2C_CHUNK_SIZE 128U

uint8_t WrMulti(VL53L5CX_Platform *p, uint16_t reg, uint8_t *data, uint32_t size)
{
	/* The firmware is in flash. Copy small blocks into EasyDMA-accessible RAM. */
	uint8_t tx[I2C_CHUNK_SIZE + 2];

	while (size && !p->last_error) {
		uint32_t count = MIN(size, I2C_CHUNK_SIZE);

		sys_put_be16(reg, tx);
		memcpy(tx + 2, data, count);
		p->last_error = i2c_write(p->bus->bus, tx, count + 2, p->address >> 1);
		reg += count;
		data += count;
		size -= count;
	}
	return p->last_error ? 1 : 0;
}

uint8_t RdMulti(VL53L5CX_Platform *p, uint16_t reg, uint8_t *data, uint32_t size)
{
	uint8_t addr[2];

	memset(data, 0, size);
	while (size && !p->last_error) {
		uint32_t count = MIN(size, I2C_CHUNK_SIZE);

		sys_put_be16(reg, addr);
		p->last_error = i2c_write_read(p->bus->bus, p->address >> 1,
					     addr, sizeof(addr), data, count);
		reg += count;
		data += count;
		size -= count;
	}
	return p->last_error ? 1 : 0;
}

uint8_t RdByte(VL53L5CX_Platform *p, uint16_t reg, uint8_t *value)
{
	return RdMulti(p, reg, value, 1);
}

uint8_t WrByte(VL53L5CX_Platform *p, uint16_t reg, uint8_t value)
{
	return WrMulti(p, reg, &value, 1);
}

void SwapBuffer(uint8_t *buffer, uint16_t size)
{
	for (uint16_t i = 0; i + 3 < size; i += 4) {
		uint8_t a = buffer[i];
		uint8_t b = buffer[i + 1];
		buffer[i] = buffer[i + 3];
		buffer[i + 1] = buffer[i + 2];
		buffer[i + 2] = b;
		buffer[i + 3] = a;
	}
}

uint8_t WaitMs(VL53L5CX_Platform *p, uint32_t ms)
{
	ARG_UNUSED(p);
	k_msleep(ms);
	return 0;
}

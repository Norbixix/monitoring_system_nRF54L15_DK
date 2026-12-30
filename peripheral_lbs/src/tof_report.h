#ifndef TOF_REPORT_H
#define TOF_REPORT_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define TOF_ZONES 64
#define TOF_TEXT_SIZE 512
#define TOF_PART_SIZE 244 /* 19-byte header + 224 bytes of rows; ATT MTU 247. */
#define TOF_DIAGNOSTIC_SIZE 512

struct tof_report {
	uint32_t sequence;
	uint32_t edge_ms;
	uint32_t sample_ms;
	uint32_t dropped_events;
	uint8_t pir;
	uint16_t packet_size;
	uint8_t stream_count;
	int error; /* Zero for a complete frame, negative errno otherwise. */
	int16_t distance_mm[TOF_ZONES];
	uint8_t targets[TOF_ZONES];
	uint8_t status[TOF_ZONES];
};

struct tof_text {
	char full[TOF_TEXT_SIZE];
	char part[2][TOF_PART_SIZE];
};

bool tof_distance_valid(const struct tof_report *report, size_t zone);
unsigned tof_valid_count(const struct tof_report *report);
void tof_format_diagnostics(const struct tof_report *report, char *text, size_t capacity);
void tof_format(const struct tof_report *report, struct tof_text *text);
size_t tof_notify_payload(const char *part, uint16_t mtu, const char **payload);

#endif

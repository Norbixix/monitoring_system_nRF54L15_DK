#include "tof_report.h"

#include <inttypes.h>
#include <stdio.h>
#include <string.h>

bool tof_distance_valid(const struct tof_report *r, size_t zone)
{
	return zone < TOF_ZONES && r->targets[zone] > 0 &&
		(r->status[zone] == 5 || r->status[zone] == 9) &&
		r->distance_mm[zone] >= 0 && r->distance_mm[zone] <= 9999;
}

unsigned tof_valid_count(const struct tof_report *r)
{
	unsigned valid = 0;
	for (size_t zone = 0; zone < TOF_ZONES; ++zone) {
		valid += tof_distance_valid(r, zone);
	}
	return valid;
}

void tof_format_diagnostics(const struct tof_report *r, char *text, size_t capacity)
{
	char statuses[257];
	unsigned targets = 0;
	for (size_t zone = 0; zone < TOF_ZONES; ++zone) {
		char cell[4];
		snprintf(cell, sizeof(cell), "%03u", r->status[zone]);
		memcpy(statuses + zone * 4, cell, 3);
		statuses[zone * 4 + 3] = zone % 8 == 7 ? '\n' : ' ';
		targets += r->targets[zone] > 0;
	}
	statuses[256] = '\0';
	snprintf(text, capacity,
		 "#%" PRIu32 " P%u error=%d\nvalid=%u/64 targets=%u/64 bytes=%u stream=%u\n"
		 "zone0: mm=%d targets=%u status=%u\nST status 8x8 (5/9=valid):\n%s",
		 r->sequence, r->pir, r->error, tof_valid_count(r), targets,
		 r->packet_size, r->stream_count, r->distance_mm[0],
		 r->targets[0], r->status[0], statuses);
}

void tof_format(const struct tof_report *r, struct tof_text *text)
{
	char rows[449]; /* Six characters per signed int16 value plus a separator. */

	memset(text, 0, sizeof(*text));
	if (r->error) {
		snprintf(text->full, sizeof(text->full),
			 "#%" PRIu32 " PIR=%u ToF ERROR %d\nedge_ms=%" PRIu32
			 " dropped=%" PRIu32 "\nCheck power/I2C; retry on PIR change.\n",
			 r->sequence, r->pir, r->error, r->edge_ms, r->dropped_events);
		for (size_t half = 0; half < 2; ++half) {
			snprintf(text->part[half], sizeof(text->part[half]),
				 "#%" PRIu32 " P%u ToF ERROR %d\nRead full map for details.\n",
				 r->sequence, r->pir, r->error);
		}
		return;
	}

	for (size_t zone = 0; zone < TOF_ZONES; ++zone) {
		char cell[7];

		snprintf(cell, sizeof(cell), "%6d", r->distance_mm[zone]);
		memcpy(rows + zone * 7, cell, 6);
		rows[zone * 7 + 6] = (zone % 8 == 7) ? '\n' : ' ';
	}
	rows[448] = '\0';

	/* Compact metadata leaves the full attribute below the 512-byte GATT limit. */
	snprintf(text->full, sizeof(text->full),
		 "#%" PRIu32 " P%u mm\n%s", r->sequence, r->pir, rows);
	for (size_t half = 0; half < 2; ++half) {
		int header = snprintf(text->part[half], sizeof(text->part[half]),
				      "#%" PRIu32 " P%u mm\n", r->sequence, r->pir);
		memcpy(text->part[half] + header, rows + half * 224, 224);
		text->part[half][header + 224] = '\0';
	}
}

size_t tof_notify_payload(const char *part, uint16_t mtu, const char **payload)
{
	static const char fallback[] = "Map ready: READ";
	size_t length = strlen(part);

	/* Never send a truncated matrix when the peer negotiates a small MTU. */
	*payload = part;
	if (mtu < 3 || length > (size_t)(mtu - 3)) {
		*payload = fallback;
		length = sizeof(fallback) - 1;
	}
	return mtu >= 3 && length <= (size_t)(mtu - 3) ? length : 0;
}

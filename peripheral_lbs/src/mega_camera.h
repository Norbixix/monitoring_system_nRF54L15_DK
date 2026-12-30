#ifndef MEGA_CAMERA_H
#define MEGA_CAMERA_H
#include <stddef.h>
#include <stdint.h>
#include <stdbool.h>
#define CAMERA_MAX_JPEG (32 * 1024)
#define CAMERA_WIDTH 320
#define CAMERA_HEIGHT 320
/* Called only from the camera worker; initializes once and enters low power. */
int mega_sleep(void);
int mega_capture(uint8_t *jpeg, size_t capacity, size_t *length);
int mega_capture_guarded(uint8_t *jpeg, size_t capacity, size_t *length,
                         bool (*allowed)(void *), void *context);
#endif

# Arducam Mega protocol provenance

The snapshot SPI implementation in `src/mega_camera.c` is adapted from:
https://github.com/ArduCAM/zephyr/tree/add_arducam_mega_driver

Reviewed commit: `60de7c4462e93637a30efd2ce6e138882e95f686`.
Reference files: `drivers/video/arducam_mega.c` and
`include/zephyr/drivers/video/arducam_mega.h`.
Copyright (c) 2023 Arducam Technology Co., Ltd. License: Apache-2.0.

The application keeps its installed Nordic SDK/Zephyr. It does not import the
fork's legacy video subsystem. The snapshot subset retains register read dummy
cycles and the first/subsequent FIFO burst distinction. It adds bounded waits,
SPI error propagation, strict 3MP ID checking (0x82/0x84), a 32 KiB image limit
and JPEG marker checks. Unsupported sensors fail without disabling PIR/ToF.
Trailing zero FIFO padding is removed after reading; JPEG SOI/EOI checks remain.

Resolution: register 0x21 = 0x0c (320x320); JPEG: 0x20 = 1;
default JPEG quality: 0x2a = 1. No full-resolution raw image is allocated.

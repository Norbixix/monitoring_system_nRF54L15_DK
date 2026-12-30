# ST VL53L5CX Ultra Lite Driver

Upstream: https://github.com/STMicroelectronics/stm32-vl53l5cx

Pinned commit: `1e6b8b35b25d59f2f256d9b6b1280b026132ab85`.
API revision: `VL53L5CX_1.3.9`. License: BSD-3-Clause (`LICENSE.md`).

The three `vl53l5cx_*` files are unmodified copies from upstream `modules/`.
They include the firmware uploaded into the ST sensor after power-on.
No STM32 HAL/BSP wrapper is used. The application-owned Zephyr platform port
is in `src/platform.h` and `src/vl53l5cx_platform.c`.

SHA-256 checksums:

| File | SHA-256 |
| --- | --- |
| LICENSE.md | 56F87432A0D96C233FEC5A5782221E2A8B67D81D907E4EC0BEA67E459E8BB70B |
| vl53l5cx_api.c | 4710BA2F0E840340D459D112F668FDF4DF41134AD9E5BD28DBE5909C76CE5253 |
| vl53l5cx_api.h | 0E62695E1B42FCB9AA8237CD6ACC5EF76B9FFC49E81CCC90E5C648993C419E52 |
| vl53l5cx_buffers.h | 86880245E6898709F8478C7CF6B13E387FE9796C2C6326A6F230ED7E55D88B87 |

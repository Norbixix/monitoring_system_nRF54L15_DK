#
# Copyright (c) 2018 Nordic Semiconductor
#
# SPDX-License-Identifier: LicenseRef-Nordic-5-Clause
#
cmake_minimum_required(VERSION 3.20.0)

find_package(Zephyr REQUIRED HINTS $ENV{ZEPHYR_BASE})
project(peripheral_lbs)

target_sources(app PRIVATE
  src/main.c
  src/event_ble.c
  src/mega_camera.c
  src/camera_ble.c
  src/tof_sensor.c
  src/tof_ble.c
  src/tof_report.c
  src/vl53l5cx_platform.c
  third_party/vl53l5cx/vl53l5cx_api.c
)
target_include_directories(app PRIVATE src third_party/vl53l5cx)

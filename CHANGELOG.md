# Changelog

## [Unreleased]

## [ 2026-11-19 ]

### Added

- Support for simultaneous connection to multiple wristbands, identified by session/MAC (`WearableId`).
- Per-session `WearableDeviceSnapshot` and `wristbandDevices` / `glassesDevices` flows to expose the state of each device.
- `DeviceEvent` (`WearableId` + `WearableEvent`) for consuming events per device.
- Per-device IMU state (`imuByDevice`, `DeviceImuTracker`) and emitter identification in samples (`WristbandImuSample.deviceId`).
- Action `WearableServiceActions.ACTION_DISCONNECT_WRISTBAND_BY_MAC` with `EXTRA_WRISTBAND_MAC` to disconnect a specific wristband.

### Changed

- Wristband management in `WearableService` changed from a single state to per-`WearableId` maps (`wristbandStatesById`, `wristbandBatteryById`, `wristbandFirmwareById`, `wristbandActivityById`).
- Global wristband state/battery/firmware are now aggregated from active sessions (backwards compatibility with legacy consumers).
- Discovery/auto-connect now allows multiple wristbands, blocking only the reconnection of the same MAC.
- `updateWristbandTrafficProfile()` now applies the sensor configuration to all connected/ready wristbands.
- IMU/TFLite inference handlers now receive a `WearableId`; ML activity is now recorded per device.
- UI/ViewModel adapted to list devices by session and to support disconnection by MAC.

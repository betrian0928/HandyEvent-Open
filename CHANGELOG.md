# Changelog

All notable changes will be documented here. HandyEvent has not published a stable release yet.

## [Unreleased]

### Added

- Device-neutral Android USB capture and EVT3 processing framework.
- Pluggable `CameraControlAdapter` boundary with fail-closed compatibility checks.
- EVT3 preview, RAW/RGB/IMU sessions, integrity metadata, playback, gallery, and export.
- P0 vibration-frequency estimation isolated from the capture path.
- Event/RGB calibration tools and experimental event-assisted interpolation modules.
- Open-source documentation, issue templates, and Android CI.

### Known limitations

- No commercial-camera control adapter is bundled in the open-source core.
- P0 frequency results are experimental and not a calibrated industrial measurement.
- The long-term application ID and Android backup policy are not finalized.

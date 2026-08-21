# HandyEvent

[简体中文](README.md) · English

**HandyEvent** is an Android field-capture and on-device algorithm framework for event cameras.
It combines EVT3 decoding, live preview, RAW sessions, phone RGB/IMU capture, calibration,
playback, export, and an algorithm runtime on a phone.

> This repository is the device-neutral open-source core. It does not include any camera
> vendor's startup sequence, private control protocol, firmware, or restricted SDK. Live camera
> support must be supplied through a clearly authorized `CameraControlAdapter`; without one, the
> app fails closed and does not initialize the device.

## Capabilities

| Area | Current capability |
|---|---|
| Capture framework | Android USB Host, asynchronous event ingestion, pluggable control boundary |
| EVT3 | RAW persistence, timestamp expansion, live decoding, and playback |
| Preview | Canvas/OpenGL rendering, rotation, time-window and display controls |
| Sessions | Optional RGB/IMU, metadata, integrity status, sharing, and LAN export |
| P0 algorithm | Event-based dominant-frequency estimation; development fan tests covered about 40–170 Hz |
| Calibration | Event intrinsics, RGB intrinsics, event/RGB stereo, and flickering ChArUco tools |
| Research | Bounded algorithm queues, event/RGB processing, and interpolation experiments |

## Hardware boundary

- Android 7.0 or newer with USB Host/OTG support;
- `DeviceProfile` describes USB identity, geometry, event format, and board transport;
- the repository contains only an EVK4 identity derived from public OpenEB information, without
  a bundled Treuzell adapter;
- unknown devices receive a diagnostic report, never guessed control commands;
- new adapters must document protocol provenance, redistribution rights, and real-device tests.

The current snapshot is intended for source review, algorithm development, and compliant hardware
integration. It does not claim plug-and-play support for a commercial camera. See
[Device compatibility](docs/DEVICE_COMPATIBILITY.md).

## Architecture

```text
CameraControlAdapter (separate, optional)
              |
Android USB capture ------------> RAW session writer
              |
              +-> bounded preview queue -> EVT3 decoder -> renderer
                                                   |
                                                   +-> algorithm coordinator
```

The control plane is isolated from the device-neutral data plane. See
[Architecture](docs/ARCHITECTURE.md) for extension points.

## Build

Recommended environment: JDK 21, Android Studio, Android SDK 36.1.

```bash
git clone https://github.com/betrian0928/HandyEvent-Open.git
cd HandyEvent-Open
./gradlew testDebugUnitTest lintDebug assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

Main dependencies: AndroidX/CameraX, OpenCV 4.10, and Material Components.

## Project status

- **Reusable core:** EVT3 decoding, preview, RAW sessions, playback, export, integrity metadata.
- **Experimental:** frequency estimation, calibration, event/RGB fusion, and interpolation.
- **External boundary:** commercial-camera adapters, firmware, and vendor SDKs are not distributed.

HandyEvent is a research and field-validation tool, not a calibrated measurement or safety-critical
instrument.

## License

Original HandyEvent code is released under [GPL-3.0-only](LICENSE). Dependencies, hardware adapters,
data, vendor material, and trademarks remain subject to their own terms; see
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

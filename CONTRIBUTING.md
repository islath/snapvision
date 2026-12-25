# Contributing to SnapVision

Thanks for helping improve SnapVision.

## Before opening an issue

- Use synthetic device names and documentation IP ranges such as `192.0.2.0/24`.
- Remove real camera frames, ADB serials, Android device IDs, hostnames, local paths and runtime `gateway/devices.json`.
- State Android/gateway versions, phone model/ROM only when needed for compatibility, and minimal logs.

## Pull requests

1. Keep changes focused and describe user-visible behavior.
2. Do not commit generated APK/wheel/build output, runtime configuration, keys, captures or measurements derived from private devices.
3. Update documentation and protocol/API version notes when formats change.
4. Preserve low-latency paths: avoid per-frame allocations, extra JPEG encodes or blocking the gateway event loop.
5. Add or update tests for protocol, state-machine, shared-memory or API changes.
6. Confirm the Apache-2.0 license is compatible with any new code/dependency and update `THIRD_PARTY_NOTICES.md`.

## Development checks

```bash
python -m compileall -q gateway
python -m pip install -e .
snapvision-gateway --version
./gradlew assembleDebug    # Windows: .\gradlew.bat assembleDebug
```

No real phone is required to test packaging/imports. Hardware-specific changes should explain which Android versions/encoder paths were tested and include sanitized observations.

By contributing you agree that your contributions are licensed under Apache-2.0.

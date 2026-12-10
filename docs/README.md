# NotiSync documentation

[Project overview](../README.md)

## Use NotiSync

- [Getting started](getting-started.md): install, grant permissions, pair with QR codes or NFC, and select apps.
- [Notification schedules](notification-schedules.md): recurring Android sending windows and app selection.
- [iOS bridge](ios-bridge.md) covers Bluetooth setup, iPhone notifications (ANCS), and media controls (AMS).
- [Desktop tools](desktop.md): install the CLI and daemon, use Run, and manage agent skills.
- [NotiSync Seal](seal.md): approve OpenPGP-signed Git commits and tags on Android.
- [SSH Agent](ssh-agent.md): use phone key providers with SSH clients on Linux, macOS, Windows, and WSL.
- [Screen sharing](screen-sharing.md): connect to a trusted Android screen.
- [Troubleshooting](troubleshooting.md): diagnose delivery, pairing, and desktop problems.

## Host or develop

- [Self-hosting](self-hosting.md): run the broker and configure authentication and push delivery.
- [Development](development.md): build from a fresh checkout, run tests, and contribute.
- [Architecture](architecture.md): understand the modules and delivery flow.
- [Security model](security.md): understand encryption, trust, key storage, and metadata.

## Component references

- [Native screen helper](../nsscreen/src/native/README.md)
- [Screen runtime release packaging](../nsscreen/src/native/runtime/README.md)
- [Vendored scrcpy integration](../scrcpy-server/upstream/README.md)
- [Screen mirroring third-party notices](../SCREEN_MIRRORING_THIRD_PARTY.md)

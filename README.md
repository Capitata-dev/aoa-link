# aoa-link

Talk between a PC and an Android phone over USB with AOA (Android Open Accessory), without switching the phone to "File transfer".

- PC side: a Rust crate built on [nusb](https://github.com/kevinmehall/nusb).
- Phone side: a Kotlin library for `UsbAccessory`.
- On Windows it uses [winusb-swap](https://github.com/Capitata-dev/winusb-swap) for the first request.

Several apps can use it on the same PC and phone without mixing up their connections.

Status: design and tests on a real phone. See [docs/design.md](docs/design.md) (Japanese).

License: Apache-2.0

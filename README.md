# SecondOS bridge

The bridge connects a phone to a watch running SecondOS, a de-Googled operating system for smartwatches built from AOSP. This repository holds all three of its parts:

- **Phone app**: Adds the watch, sends notifications to it, sets it up and saves its health data to Health Connect
- **Watch service**: The watch’s side of the connection
- **Protocol** (`protocol`): What both sides speak

The connection runs over Bluetooth, with its own end-to-end encryption on top.

## Protocol

The `protocol` module defines the frames, the messages, the format of the QR code and the Noise handshakes:

- **KK**: Every session
- **IKpsk2**: Pairing with a QR code
- **XXpsk3**, after J-PAKE: Pairing with a typed code

License: GPL-3.0 (`LICENSE`).

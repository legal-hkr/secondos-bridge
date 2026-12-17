# SecondOS bridge

The link between a watch running SecondOS and the user's phone: the shared protocol, the watch's bridge service and the phone app.

- `protocol` – the protocol both sides speak: frames, messages, the Noise handshakes (KK for every session, IKpsk2 for pairing by a QR code, XXpsk3 after J-PAKE for pairing by a typed code) and the QR code's format.

Licensed under the GNU General Public License v3.0.

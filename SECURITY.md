# Security

synq's job is to move your notifications, clipboard and files between two of your own devices,
so security problems matter more than any other kind of bug.

## Reporting a vulnerability

Please report it privately: on GitHub, open the **Security** tab of this repository and click
**Report a vulnerability**. Don't open a public issue.

Useful to include: what an attacker needs (same network, a paired device, physical access…),
what they can do, and the steps to reproduce it.

## What synq promises

The README's [Security](README.md#security) section lists what synq guarantees, and
[`protocol/PROTOCOL.md`](protocol/PROTOCOL.md) how. Anything that breaks one of those is in
scope, for example: an unpaired device sending, reading or changing anything; pairing while the
Mac isn't showing the QR code; a received file name escaping the Downloads folder; clipboard,
notification or file contents ending up in logs.

Only the latest release is supported.

# synq protocol, version 1

This document is the whole contract between synq implementations. An implementation is
conformant when it follows this document and passes every case in `vectors/`.

The key words MUST, MUST NOT, SHOULD and MAY are used as in RFC 2119.

## 1. Roles

Two devices take part: a **host** and a **client**. The host listens for connections; the
client opens them. In synq v1 the Mac is the host and the phone is the client. Nothing in the
protocol depends on the platform; only on the role.

The client is responsible for keeping the session alive. The host never opens connections.

## 2. Identity

Each device has one long-lived key pair: ECDSA on P-256. The device wraps its public key in a
self-signed X.509 certificate (signature `ecdsa-with-SHA256`, key usage `digitalSignature`).
Certificate subject, issuer, serial and validity dates carry no meaning: implementations MUST
NOT reject a certificate because of them.

The **fingerprint** of a device is the SHA-256 of the DER-encoded `SubjectPublicKeyInfo` of its
certificate, written as base64url without padding (43 characters).

The fingerprint is the device's identity. A device is *paired* with a peer when it has stored
the peer's fingerprint. Names, addresses, discovery records and anything said in a message are
never identity.

## 3. Discovery

Discovery only tells the client where the host might be. It grants nothing.

- The host advertises DNS-SD service `_synq._tcp` with TXT key `v=1`. It does not advertise
  its fingerprint (that would be a stable tracking id on every network); a client that finds
  several hosts tries each and keeps the one whose TLS fingerprint matches.
- The client MAY also use a stored address from an earlier session, or an address the user
  typed. The default port is **47474**.
- Whatever the source, the client MUST verify the host's fingerprint in TLS (section 4) before
  sending anything.

## 4. Transport

Every connection is TCP carrying TLS 1.3. Earlier TLS versions MUST be refused.

- ALPN protocol id: `synq/1`.
- Both sides present their certificate (mutual authentication).
- The client accepts the host's certificate only if its fingerprint equals the stored (or QR
  supplied) host fingerprint.
- The host accepts the client's certificate only if its fingerprint is a paired client, **or**
  pairing mode is open (section 6). With pairing mode closed, an unknown client MUST be rejected
  during the handshake.
- Normal certificate path validation is not used; pinning replaces it.
- Session resumption (session tickets, PSK) and early data (0-RTT) MUST be disabled on both
  sides. Every handshake presents and verifies certificates, so unpairing takes effect at the
  next connection.

There are two kinds of connection, both on the same port:

- **Control connection**: one per paired peer, long-lived, carries messages (section 7). When
  a new control connection from a fingerprint completes `hello`, the host closes any older
  control connection from that fingerprint.
- **Data connection**: one per file transfer, short-lived (section 8).

## 5. Framing

All bytes on a control connection, and the first frame on a data connection, are frames:

```
+----------------+---------+------------------+
| length: u32 BE | type:u8 | payload          |
+----------------+---------+------------------+
  length = 1 + payload length
```

- `length` counts the type byte and payload, not itself. `length` 0 is invalid.
- `length` greater than **1 048 577** (1 MiB payload + type byte) is invalid. A receiver MUST
  NOT allocate a buffer from an invalid length; it MUST close the connection.
- Type `0x01`: payload is one JSON message (section 7), UTF-8. A payload that is not valid
  UTF-8, not JSON, or whose top level is not an object is ignored like an unknown message.
- Any other type: the receiver MUST skip the frame and continue. Types are reserved for later
  versions.

## 6. Pairing

Pairing happens once. The host opens pairing mode by showing a QR code that encodes a URI:

```
synq://pair?v=1&fp=<host fingerprint>&t=<token>&p=<port>&h=<addresses>&n=<host name>
```

- `v`: protocol version, `1`.
- `fp`: host fingerprint.
- `t`: a fresh random 16-byte token, base64url without padding (22 characters).
- `p`: TCP port, decimal.
- `h`: one or more host addresses (IPv4 or IPv6 literals, or DNS names) separated by `,`.
- `n`: host display name, percent-encoded UTF-8. Optional.
- Unknown parameters MUST be ignored. A missing or malformed `v`, `fp`, `t`, `p` or `h` makes
  the URI invalid. `v` other than `1` makes it unsupported.

Flow:

1. The client scans the QR, connects to an address from `h`, and runs TLS, pinning `fp`.
2. The host, with pairing mode open, accepts the client's unknown certificate for this
   connection only. On such a connection the first message MUST be `pair.request` and MUST
   arrive within 10 seconds; anything else closes the connection. A client whose key is
   already paired MAY also start with `pair.request` while pairing mode is open (it unpaired
   while the host could not be told); the host handles it the same way.
3. The client sends `pair.request` with the token. The host checks that pairing mode is still
   open, then compares the token in constant time.
4. On match, the host stores the client's fingerprint (taken from the TLS session, never from a
   message), sends `pair.ok`, closes pairing mode and invalidates the token. The connection then
   continues as a normal control connection, starting with `hello` (section 7.1).
5. On mismatch, the host sends `pair.fail` and closes the connection. After **3** failed
   attempts the host MUST close pairing mode.

Pairing mode closes when the QR is no longer shown, after a successful pairing, or after 3
failures. Closing it, for any reason, invalidates the token and closes every connection whose
client is not paired. The client stores the host fingerprint and the address it reached.

Anyone on the network who can reach the host can use up the 3 attempts and close pairing mode.
That is accepted: it is only a denial of service, and the user can show the QR again.

Unpairing: a device deletes the peer's fingerprint, and from then on the peer can no longer
connect. If a control connection to that peer is open at that moment, the device first sends
`unpair` (section 7.1) on it and then closes it; the receiver deletes the sender's fingerprint
too, and a client stops reconnecting. The message is a courtesy: when the peer is unreachable it
keeps the fingerprint until its user removes it, and its connections are refused meanwhile.

## 7. Messages

A message is a JSON object with a string field `t` (its type) and the fields listed for that
type. Rules for every receiver:

- Unknown `t`: ignore the message.
- Unknown fields: ignore them.
- A known `t` with a missing or wrongly typed required field: ignore the message.
- Optional fields may be absent or `null`.
- A string containing an unpaired UTF-16 surrogate (for example `"\ud800"`) is wrongly typed.

Integers are JSON numbers without fraction or exponent that fit in a signed 64-bit integer; a
number with a fraction where an int is required makes the field wrongly typed. Times are
integers, milliseconds since the Unix epoch. Text fields are UTF-8 strings.

A sender MUST NOT send a frame larger than the maximum (section 5). Text that would not fit is
shortened where the type allows it (`notif` `title` and `text`) and otherwise not sent; the
sender should tell its user (for example, "clipboard too large to send").

### 7.1 Session

| t | direction | fields | meaning |
|---|---|---|---|
| `hello` | both | `v` int, `name` string, `platform` string | First message from each side on a control connection. `platform` is e.g. `"android"`, `"macos"`. If `v` differs from its own, a side sends `error` (`code` = `"version"`) and closes. |
| `ping` | both | `n` int | Keepalive. The peer answers `pong` with the same `n`. |
| `pong` | both | `n` int | Answer to `ping`. |
| `error` | both | `code` string, `msg` string (optional) | Sent before closing on a protocol error. |
| `unpair` | both | (none) | The sender has deleted the receiver's fingerprint (section 6) and closes the connection. The receiver deletes the sender's fingerprint. It is valid only on a control connection after the hellos, so it always comes from the pinned peer. |

The client sends `hello` first, the host answers with its own `hello`. Before both hellos are
exchanged any other message is a protocol error: the receiver sends `error` (`code` =
`"order"`) and closes (pairing, section 6, is the only exception).

After the hellos, the client sends its current state: `battery`, and a `notif` for every
notification it currently mirrors. The host first forgets every notification it was showing
from that client, so nothing removed during a disconnection stays visible. If the client is
ringing it sends `ring` with `on` true; otherwise the host treats ringing as stopped.

Keepalive: the host is usually on mains power and the client is usually a phone that sleeps,
so the host drives liveness. The host SHOULD send `ping` when nothing has arrived on a control
connection for 5 minutes, and close it if nothing arrives within 60 seconds after that. Any
frame counts as a sign of life. A sleeping client needs no timer of its own for this: the
incoming packet wakes it, it replies `pong`, and it may sleep again at once. A client that has
heard nothing for longer than 5 minutes plus the pong timeout may treat the session as dead. The client MAY also ping (for example when it
wakes up and wants to know at once whether the session still works); it should then treat the
session as dead if no `pong` arrives within 30 seconds. Either side may close at any time; the
client reconnects.

### 7.2 Pairing

| t | direction | fields |
|---|---|---|
| `pair.request` | client → host | `token` string, `name` string, `platform` string |
| `pair.ok` | host → client | `name` string |
| `pair.fail` | host → client | `reason` string (optional) |

### 7.3 Features

| t | direction | fields | meaning |
|---|---|---|---|
| `battery` | client → host | `level` int 0–100, `charging` bool | Sent after `hello` and on every change. |
| `ring` | both | `on` bool | Host → client: start or stop ringing. Client → host: reports the client's ringing state when it changes (for example the user stopped it on the phone, or it timed out). |
| `clip` | both | `text` string | Put `text` on the receiver's clipboard. Also used to send plain text. A receiver ignores an empty `text`. |
| `url` | both | `url` string | Open (or offer to open) the URL on the receiver. Receivers MUST only act on `http` and `https` URLs. |
| `notif` | client → host | `key` string, `pkg` string, `app` string, `title` string (opt.), `text` string (opt.), `time` int | A notification was posted or updated on the client. `key` identifies it; a `notif` with a known `key` replaces the earlier one. `time` is when it was posted, in milliseconds since the Unix epoch (the host may show old ones without a banner). |
| `notif.gone` | client → host | `key` string | The notification was removed on the client. |
| `notif.dismiss` | host → client | `key` string | The user dismissed it on the host; the client should remove it. |
| `file.offer` | both | `id` string, `name` string, `size` int ≥ 0 | The sender has a file for the receiver (section 8). |
| `file.result` | both | `id` string, `ok` bool, `reason` string (opt.) | Receiver reports the outcome of a transfer. |
| `file.cancel` | both | `id` string | Either side abandons a transfer. |

## 8. File transfer

Files never travel on the control connection. Because only the client opens connections, the
client opens the data connection in both directions.

1. The sender sends `file.offer` with a fresh random `id` (16 bytes, base64url, 22 characters),
   the file name and the exact size in bytes.
2. The client opens a data connection (same port, same TLS pinning as a control connection;
   no pairing, no `hello`) and sends one frame of type `0x01` containing
   `{"t":"file.open","id":<id>,"dir":"push"|"pull"}`.
   - `push`: the client is the sender. After the frame it writes the file.
   - `pull`: the host is the sender. After the frame it writes the file.
3. The file bytes follow as a raw stream: exactly `size` bytes, then 32 bytes holding the
   SHA-256 of those bytes. No framing applies after the `file.open` frame.
4. The receiver writes to a temporary file, checks size and hash, and only then moves the file
   to its destination under a sanitized name (section 9). The temporary file's name MUST NOT be
   derived from the received name. The move MUST fail rather than replace an existing file
   (exclusive rename); on a clash the receiver picks another name and tries again. It reports
   `file.result` on the control connection and the data connection is closed.

The client may open the data connection for a `push` right after sending `file.offer`, so the
host can read `file.open` before the offer: it SHOULD then stop reading that connection and wait
up to 5 seconds for the offer before closing it.

The host MUST accept a `push` only for an `id` the client offered, and serve a `pull` only for
an `id` the host offered, and only on a data connection whose TLS fingerprint is the peer the
offer was exchanged with. Each `id` can be opened once. An offer that has not been opened
within 60 seconds expires. Any error, or `file.cancel`, closes the data connection and deletes
the temporary file. A failed transfer is not resumed; the sender may send a new offer with a new
`id`. A receiver without enough free space for `size` answers `file.result` with `ok` false and
`reason` `"space"` instead of starting.

## 9. File names

A received file name is untrusted. Before use, the receiver MUST turn it into a safe name, and
conformant implementations produce the same result for the same input (see
`vectors/filenames.json`):

1. Split on `/` and `\`, keep the last component.
2. Remove control characters U+0000–U+001F, U+007F–U+009F, and the bidirectional formatting
   characters U+200E, U+200F, U+202A–U+202E, U+2066–U+2069 (they can make `exe` look like
   `jpg`).
3. Replace `:` with `_`.
4. Trim spaces and `.` from the end.
5. Trim spaces from the start, then replace leading `.` characters with `_` (no hidden files).
6. If the result is empty, use `file`.
7. If the result is longer than 255 bytes in UTF-8, remove whole code points from the end of
   the *stem* until the name fits. The extension is the part from the last `.` when that part is
   at most 32 bytes in UTF-8; the stem is everything before it. With no such extension the stem
   is the whole name. Then apply step 4 again.

What happens on a name clash (for example `name (1).ext`) is up to the implementation; it MUST
NOT overwrite an existing file.

## 10. Security notes for implementers

- Identity comes from TLS only. Never take a fingerprint, name or address from a message or a
  discovery record as proof of anything.
- Store the private key in the platform key store (Keychain, Android Keystore) where possible.
- Do not log message contents (clipboard, notifications) by default.

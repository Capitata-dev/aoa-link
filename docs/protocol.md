# aoa-link protocol, version 1

This is the format both sides put on the accessory's two bulk endpoints after the phone has switched to accessory mode. The Rust crate (`src/frame.rs`, `src/hello.rs`) and the Kotlin library (`Frame.kt`, `Hello.kt`) implement it, and their unit tests check the same bytes.

## Switching to accessory mode

This part is Google's AOA protocol, not aoa-link's. It is listed here for completeness. All are vendor requests to the device on the control endpoint.

| Request | Type | Value | Index | Data |
|---|---|---|---|---|
| 51 `GET_PROTOCOL` | IN `0xC0` | 0 | 0 | 2 bytes, little-endian version (0 = not supported) |
| 52 `SEND_STRING` | OUT `0x40` | 0 | 0–5 | UTF-8 string with a trailing NUL |
| 53 `START` | OUT `0x40` | 0 | 0 | none |

String indexes: 0 manufacturer, 1 model, 2 description, 3 version, 4 URI, 5 serial. Android matches 0 and 1 against the phone app's `accessory_filter.xml`.

After `START` the phone re-enumerates with vendor `0x18D1` and product `0x2D00`–`0x2D05`. Interface 0 is the accessory and has one bulk IN and one bulk OUT endpoint.

## Frames

Everything after the switch is a sequence of frames:

```
offset  size  field
0       1     kind
1       4     stream   (unsigned, big-endian)
5       4     length   (unsigned, big-endian, at most 1 048 576)
9       n     payload  (length bytes)
```

| Kind | Name | Stream | Payload |
|---|---|---|---|
| 0 | NOOP | 0 | empty; the reader skips it |
| 1 | HELLO | 0 | see "Handshake" |
| 2 | HELLO_ACK | 0 | see "Handshake" |
| 3 | DATA | any | application data |
| 4 | END | any | empty; the sender sends no more DATA on this stream |
| 5 | BYE | 0 | a reason in UTF-8, may be empty; the sender is closing the link |

A reader that sees an unknown kind, a length over the limit, or a frame that breaks the stream or payload column above (for example a BYE on stream 3, or an END with a payload) must close the link.

Frames are a byte stream. One USB transfer may hold several frames, and a frame may span several transfers. Readers must not assume that frames and transfers line up.

### Padding

A USB bulk transfer ends with a short packet. If one write is an exact multiple of the endpoint's packet size (64, 512 or 1024 bytes) and no zero-length packet follows, the reader may wait for more data that never comes. Android's accessory driver does not always send zero-length packets, and an app cannot ask for one.

So **each write must not be a multiple of 64 bytes**. When the frames of one write add up to a multiple of 64, the sender appends one NOOP frame (9 bytes), which makes the length not a multiple of 64 (and so not of 512 or 1024).

### Buffer sizes

Android's accessory driver handles at most 16 KiB per read or write request. Both implementations use 16 KiB transfers. The phone side always reads with a 16 KiB buffer.

The phone writes a long buffer as several 16 KiB requests, and those middle pieces are multiples of 64 bytes. The PC must therefore read with transfers of exactly 16 KiB (or a size that divides 16 KiB): each full piece then completes one transfer without a short packet. A PC reader with larger transfers could wait for a short packet that never comes.

## Handshake

The PC speaks first. Payload of HELLO and HELLO_ACK:

```
offset  size  field
0       4     magic "AOAL" (41 4F 41 4C)
4       2     protocol version (big-endian), 1 for this document
6       1     app id length n (1–64)
7       n     app id, ASCII from A-Z a-z 0-9 . _ -
```

1. The PC sends HELLO with its app id and version.
2. The phone answers HELLO_ACK with **its own** app id and version if the app id is the same and it speaks the version. Otherwise it sends BYE with a reason and closes.
3. The PC checks HELLO_ACK the same way and sends BYE if it does not match.

Nothing else may be sent before the handshake is complete. The PC's first write may wait until the phone app opens the accessory, which can include a permission dialog. Allow a minute.

The app id keeps two apps that both use aoa-link from talking to each other by mistake, for example when another app left the phone in accessory mode. It is not authentication: the id is public, so it stops accidental mix-ups, not a hostile app that copies the id. An app that needs to know who it is talking to must check that at its own layer (for example with a signature or a shared secret).

## Streams

Stream numbers are chosen by the application. aoa-link guarantees only that:

- DATA frames on one stream arrive in order;
- END closes the stream in that direction only;
- a stream number may be used again after END.

Streams in the two directions are independent. A request/response pattern such as "PC sends on stream 7, phone answers on stream 7" is a convention of the application.

Large data is split into frames of at most 64 KiB by both implementations. Receivers must accept any size up to the 1 MiB limit.

## Closing

Either side may send BYE and then close. After BYE neither side sends anything more: the receiver delivers BYE once and then reports the link closed, and data that arrives after BYE is not delivered. Unplugging the cable, or the phone leaving accessory mode, ends the link without BYE. Both sides report this as an error from their next read or write.

A cable pull can cut a frame in the middle, so a reader may first see bytes that do not decode. When the device no longer answers, implementations should report the disconnection rather than the garbled frame.

## Versioning

The version in HELLO changes when the frame format or the meaning of the kinds above changes. New frame kinds need a new version, because version 1 readers close the link on unknown kinds.

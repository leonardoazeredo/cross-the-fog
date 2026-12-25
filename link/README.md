# link/

The local link between the phone app and the watch app (ADR 0002 and 0009): written once here, built into both apps, tested on the JVM with no hardware. Nothing in this module touches Android classes, a radio, storage or permissions; those sit behind interfaces implemented by each app.

## Two builds, one source

- The phone app's Expo build includes it through `mobile/plugins/withLinkProject.cjs` (Gradle 9.4.1, Kotlin 2.2.10) and `mobile/modules/platform` depends on it.
- `watch/` includes it in `watch/settings.gradle.kts` (Gradle 9.8.2, Kotlin 2.4.21) and `:app` depends on it.

The Kotlin plugin version comes from whichever build includes the project, so `build.gradle.kts` applies it without one. **Nothing newer than Kotlin 2.2 may be used here**: the phone build is the older of the two, and `build.gradle.kts` sets `languageVersion` and `apiVersion` to 2.2 so a newer feature fails to compile in both builds instead of only in the phone's. Raise them when the phone build's Kotlin reaches the next version. The JVM target is 17, as in `watch/`.

## Protocol and framing

Version 1, in `codes.madera.crossfog.link`:

- `Framing`: a frame is a 4-byte big-endian length then the body; at most 16 MiB (`MAX_FRAME_BYTES`), no empty frame; the length is checked before a body byte is read.
- `Messages`: the twelve messages (seven for a normal session, five for pairing) as `{"v":1,"type":...}` JSON objects. Every field is checked for type, presence and bounds before a value exists; a message that fails the check is a `ProtocolException` whose `error` is a `ProtocolError` and whose message never holds input.
- `StrictJson`: a strict RFC 8259 check of the one object, run before org.json builds anything. Android's org.json skips comments, reads `0x1` and `01`, reads `-0` as the integer 0 (the JVM one as a double), and keeps the last of two equal keys; the JVM artifact the tests run on does none of that, so the rule is decided here and is the same on both.
- `Revision`: SHA-256 of a route's GPX text as UTF-8, 64 lowercase hex digits. It hashes the text as it encodes it, a chunk at a time, so a 16 MiB track is not copied into a byte array first.
- Reading one maximum-size item (`Items`, `Messages.parseObject`) keeps no decoded copy for the UTF-8 check and does not build the frame to size it (`Messages.encodedSize`, which a test pins to `encode`'s length): about two copies of the item are allocated on Android (the JVM's Maven org.json builds each string through a builder and makes about four), down from about fourteen; `ReadMemoryTest` and the phone module's `ReadAllocationTest` hold those bounds.
- `Protocol`: the versions spoken and how two ends agree on one. A `hello` is always `v` 1 and lists every version its sender speaks; a v1 endpoint that gets no common version answers with its own `hello` and closes.
- `Items`: the same offers as a staged or queued file holds them, with no envelope (the phone module reads those).
- `src/test/resources/vectors/messages.json`: frames in and what each must give, run by `:link:test` and by the phone module's tests (made-up data only).

## Endpoints

`PhoneEndpoint` and `WatchEndpoint` (over the shared `Endpoint`) are the two ends of one session on one stream. They are state machines the caller drives, with no thread, no sleep and no clock of their own (`SessionDriver`, below, is the caller that has the threads):

- The caller owns the stream and the threads, and calls `open()`, `onBytes(bytes, offset, length)`, `onClosed()`, `tick()` (when `nextDeadline()` has passed on the injected `Clock`) and `wake()` (an item was queued) one at a time, from one thread or under one lock. Nothing in an endpoint blocks, and a TLS engine (which wraps and unwraps without threads) feeds it the same way.
- Outside `link/` are only the interfaces in `Ports.kt`: `ByteStream`, `Clock`, `PhoneRouteStore`, `ActivitySink`, `WatchRouteStore`, `ActivityOutbox`, `LinkEvents`. The stores hold only what is queued and what is delivered; what is in flight lives in the endpoint, so a lost session needs no recovery. The caller makes a new stream and endpoint, the stores still say what is queued, and a resend is answered by the peer with the confirmation and no second write (the stores say `ALREADY_HELD` for the same activity id, or the same route id and revision).
- One item per direction is outstanding at a time (stop and wait). `Framing.Decoder` cuts frames from bytes of any chunking.
- Nothing is sent before the peer's hello has agreed a version. Both ends send their hello when the link opens, so a peer with no common version has already been answered with ours when the endpoint closes.
- `ByteStream.write` must not wait for the peer to read (queue the bytes for a writer the caller drains beside its reads), or two ends writing a large item at once could both block with no way to read or tick. The confirmation wait therefore covers the whole transfer, and as a confirmation queues behind the item its sender has on the way, it covers both items when both ends send. At the default `LinkConfig.confirmTimeoutMs` of 60 s, 16 MiB each way needs about 280 kB/s when each direction has its full speed at once, and about 560 kB/s when the two share the bandwidth (32 MiB in 60 s). A slower link would time out every time, so each radio slice sets `confirmTimeoutMs` for its own speed: `WifiLimits` has 180 s for both ends over Wi-Fi (about 190 kB/s), and there the phone waits 60 s and the watch 15 s for a quiet peer. These are guesses until a real device has run them.
- `LinkEvents.closed(reason, itemId)` names the item a failing store or an unframeable item was about when it closed the session. That item is first in the queue next session, so a caller that sees the same id fail every time sets it aside (stores queue through `Items`, which already refuses an item whose wire form is over the cap).
- Anything unexpected ends the session with one `CloseReason` and leaves the stores as they were: nothing is confirmed that was not stored, and a confirmation is never acted on that does not match what is outstanding. On a timeout the endpoint closes rather than resends on the same stream, because its own resend would earn a second, legitimate confirmation. The confirmation wait starts when the write returns, which is when the item is queued and not when it is sent, and a `ping` does not extend it.

### Both ends

| State | Event | Next | Action |
|---|---|---|---|
| New | `open()` | AwaitingHello | write our hello; the hello wait starts |
| AwaitingHello | hello with a common version | Ready | `ready()`; send the next queued item |
| AwaitingHello | hello with none | Closed `NO_COMMON_VERSION` | none: our hello already went out |
| AwaitingHello | any other message | Closed `UNEXPECTED_MESSAGE` | none |
| AwaitingHello | `tick()` past the hello wait | Closed `TIMEOUT` | none |
| Ready | hello again | Closed `UNEXPECTED_MESSAGE` | none |
| Ready | ping | Ready | none |
| Ready | `tick()` past the wait for a confirmation | Closed `TIMEOUT` | the item stays queued |
| AwaitingHello, Ready | bytes that are not a frame or message | Closed `BAD_FRAME` | none |
| AwaitingHello, Ready | `onClosed()` | Closed `PEER_CLOSED`, or `CUT_MID_FRAME` inside a frame | the partial frame is dropped unread |
| AwaitingHello, Ready | a write fails | Closed `WRITE_FAILED` | the item stays queued |
| AwaitingHello, Ready | an item cannot be framed | Closed `UNSENDABLE_ITEM` | the item stays queued |
| any | `close()` | Closed `LOCAL` | none |
| any | a call into the endpoint throws, and the `SessionDriver` closes it | Closed `CALL_FAILED` | the item stays queued |

### Phone, in Ready (Idle: no route offered; Offered: one route's id and revision outstanding)

| State | Event | Next | Action |
|---|---|---|---|
| Idle | ready, `wake()`, or a route delivered; queue empty | Idle | none |
| Idle | the same, a route queued | Offered | read it from the store, write `routeOffer`, start the wait |
| Idle | the same, and the first queued is the route refused in this session (same id and revision) | Idle | none: nothing behind it is sent until the app sets it aside or stops offering it |
| Offered | `routeSaved` with the offered id and revision | Idle | `markDelivered(id, revision)` (compare and mark in the store); send the next route |
| Offered | the same, and `markDelivered` throws | Closed `STORE_FAILED` | the route stays queued |
| Idle, Offered | `routeSaved` for another id or revision, a second one, or one with nothing offered | Closed `UNEXPECTED_MESSAGE` | the store is not touched |
| Idle, Offered | `activityOffer` | same | `ActivitySink.store`; on `SAVED` or `ALREADY_HELD` write `activityStored` |
| Idle, Offered | `activityOffer`, and the sink throws anything but `ItemRefusedException` | Closed `STORE_FAILED` | no confirmation; the watch keeps it |
| Offered | `itemRefused` with kind `route` and the offered id | Idle | `LinkEvents.itemRefused` (the app sets the route aside, never deletes it); the same id and revision is not offered again in this session; send the next route; if the app's call throws, the session closes `STORE_FAILED` naming the route, which stays queued |
| Idle, Offered | `itemRefused` of any other kind or id, a second one, or one with nothing offered | Closed `UNEXPECTED_MESSAGE` | none |
| Idle, Offered | `activityOffer`, and the sink throws `ItemRefusedException` | same | write `itemRefused` (kind `activity`); the session stays open |
| Idle, Offered | `routeOffer` or `activityStored` | Closed `UNEXPECTED_MESSAGE` | none |

### Watch, in Ready (Idle: no activity offered; Offered: one activity's id outstanding)

| State | Event | Next | Action |
|---|---|---|---|
| Idle | ready, `wake()`, or an activity deleted; outbox empty | Idle | none |
| Idle | the same, an activity queued | Offered | read it from the outbox, write `activityOffer`, start the wait |
| Idle | the same, and the first queued is the activity refused in this session (same id) | Idle | none: nothing behind it is sent until the app sets it aside or stops offering it |
| Offered | `activityStored` for the offered id | Idle | `delete(id)`; send the next activity |
| Offered | the same, and `delete` throws | Closed `STORE_FAILED` | the activity stays queued |
| Idle, Offered | `activityStored` for another id, a second one, or one with nothing offered | Closed `UNEXPECTED_MESSAGE` | the outbox is not touched |
| Idle, Offered | `routeOffer` | same | `WatchRouteStore.save`; on `SAVED` or `ALREADY_HELD` write `routeSaved` with the revision received |
| Idle, Offered | `routeOffer`, and the store throws anything but `ItemRefusedException` | Closed `STORE_FAILED` | no confirmation; the phone keeps it |
| Offered | `itemRefused` with kind `activity` and the offered id | Idle | `LinkEvents.itemRefused` (the app sets the activity aside, never deletes it); that id is not offered again in this session; send the next activity; if the app's call throws, the session closes `STORE_FAILED` naming the activity, which stays queued |
| Idle, Offered | `itemRefused` of any other kind or id, a second one, or one with nothing offered | Closed `UNEXPECTED_MESSAGE` | none |
| Idle, Offered | `routeOffer`, and the store throws `ItemRefusedException` | same | write `itemRefused` (kind `route`); the session stays open |
| Idle, Offered | `routeSaved` or `activityOffer` | Closed `UNEXPECTED_MESSAGE` | none |

### Memory

An endpoint keeps one id (and for a route a revision) of what it has offered, never the item. A send reads the item from the store, and `Messages.encode` builds the JSON text and its UTF-8 bytes from it; the length goes out as its own 4-byte write rather than joined to the body (`Framing.prefix`), so there is no third copy of the body. A receive holds one array of the frame's size while it arrives (`Framing.Decoder` allocates as bytes come, doubling, so while it grows it also holds the array it replaces) and then `Messages.parse` makes what it makes (the decoded text, the parsed fields). An item of 16 MiB is therefore held in several copies at the peak, as before; nothing in the endpoints adds one, and shrinking them is #478.

Under a `SessionDriver` a send adds one more: the encrypted records wait in its queue until the writer has sent them, so a whole item (and about 22 bytes for each 16 KiB record) can be held there, beside the body it was made from while TLS encrypts it and alone after that. Stop and wait keeps it to one item; confirmations are the only other thing queued. The queue holds at most 32 MiB (twice `Framing.MAX_FRAME_BYTES`, the record being sent included): a peer that keeps sending small items and never reads would otherwise fill it with their confirmations, and the write that would go past it ends the session with `WRITE_FAILED`. A receive adds one 16 KiB chunk, since the reader hands over one at a time and waits.

## Running a session

`SessionDriver` runs one `SecureSession` over an `InputStream` and an `OutputStream` (a TCP or an RFCOMM socket's) and is the only thing in `link/` with threads: one that makes every call into the session, one that reads and one that writes. The app gives it the streams, how to end the output and how to close both, the clock, the `LinkConfig` and a function that makes the session from a `ByteStream`; it calls `start()`, then `wake()` and `close()` from any thread, also from inside a store or a `LinkEvents` callback, since neither waits.

- **Two ends.** `closedWith` says the session is over; `onEnd` says the driver is: both streams are closed and its threads are done. Before that its queue is sent and the peer's end of stream read, unless a send failed or `closeTimeoutMs` ran out; `onEnd` comes then too. On pairing the difference matters: the phone stores its pin only when the watch's last message arrives.
- **After the session** the driver sends what is queued, ends its output, and reads and discards until the peer ends its own, all within `closeTimeoutMs` (10 s). Closing a TCP socket with unread input drops what was just sent. A transport that cannot end its output alone makes both ends wait out that limit every time. When the limit passes with something unsent, one fixed line is logged: the reason in `closedWith` (`PAIRING_COMPLETE`, say) was given before that.
- **Silence.** When the session has no wait of its own running (`nextDeadline()` is null) and no byte has arrived for `silenceTimeoutMs` (60 s), the driver closes it with `LOCAL`: a peer that vanished halfway through sending an item would hold it for ever. An idle session ends the same way; the next trigger opens a new one. Over Wi-Fi it is the watch that ends a quiet session: it waits 15 s and the phone 60 s (`WifiLimits`).
- **A send that fails** ends the session once the reader has taken what had already arrived (a confirmation may be in it), or after `closeTimeoutMs` if the peer goes on sending; a write after it throws.
- **A throw** that gets out of the session, an `OutOfMemoryError` from a store, say, is logged by its class and ends the session with `CALL_FAILED`, and the driver. Uncaught on Android it would end the process, and the watch's may be recording a walk. What a `LinkEvents` callback throws (`ready`, `closedWith`) takes the same way, an ordinary `Exception` too: `TlsSession` hands it on as it is instead of taking it for a TLS failure. An `Exception` from a store does not get that far, and then no line is logged: the endpoint turns it into `STORE_FAILED`, as it does one from `itemRefused`.

In a normal session the phone listens and the watch dials (`PhoneListener` in `mobile/modules/platform`, which `PhoneListening` starts and stops; nothing in the app calls that yet). **The newest accepted watch wins:** a connection that gets ready ends every ready one the phone accepted before it (with `LOCAL`, or with `STORE_FAILED` when that one then comes to store a walk, which stays on the watch), since the watch dials again only when it has given the old one up, and the phone might not notice that for minutes. It is the order of accepting and not of getting ready: a connection the watch has given up can still get ready from bytes that had arrived, and then, while a newer one is ready, ends itself and offers nothing. If the newer one has ended by then, it stays open, and a watch that comes back replaces it. Two sessions can overlap for a moment, on two threads, so an app's stores and events must stand that.

The pin is read in the handshake only, so a session outlives an unpair until it is told to close. Either app's connection then begins no store and offers nothing more, also from bytes that had arrived: a store that is refused so throws, and the other end keeps its item.

`PhoneService` holds what the two apps must agree on to find each other over Wi-Fi: the service type, its name, and the port the phone asks for first. When that port is taken the phone uses another, so the announced one counts. The watch looks for the type and never for the name. `ownAddress` picks the address to listen on.

## TLS and pairing

Every byte of a session is inside mutually authenticated TLS 1.3, on the platform's TLS (`SSLEngine`); `link/` writes no cryptography, only `MessageDigest`, `Mac`, `SecureRandom` and `MessageDigest.isEqual`.

- **Roles.** The TLS server is the watch in a pairing session (it shows the QR and listens) and the phone in a normal one (the phone listens). Which end is the TLS server is separate from which `Endpoint` it runs. A server always asks for a client certificate.
- **`Tls.engine`** builds a fresh context per engine (no session cache spans sessions, so nothing is resumed and every handshake asks the trust manager), enables `TLSv1.3` only and sets no SNI or host name. `TlsSession` then refuses a session whose negotiated protocol is not `TLSv1.3`. The cipher suite list is the platform's: Conscrypt ignores a TLS 1.3 suite list ("any attempt to disable them via a call to setEnabledCipherSuites() is ignored", Conscrypt `CAPABILITIES.md`), so a list set here would only bind the JVM.
- **`PinningTrustManager`** is the only trust decision and never reads the system store, dates, names or issuers. It accepts one certificate (a chain of two is refused) holding an EC P-256 key whose SHA-256 of the SPKI (`Spki.hash`) equals the pin, compared with `MessageDigest.isEqual`. Dates are ignored on purpose: the certificate only carries the key, a watch with a wrong clock must not lose its link, and a key is retired by pairing again. `pinned(PinStore)` reads the pin at each handshake, so unpairing and pairing again apply to the next session. The one other manager, `acceptingAnyKey()`, is the watch's in a pairing session: it records the phone's key hash and trusts nothing; the key is pinned only after the code proof.
- **`Identity`** (certificate chain and a `PrivateKey` that may be non-extractable) and **`PinStore`** (`get`, `put` replacing in one step, `clear`, which throws when it cannot tell that the pin is gone, and `clearIfStale`, which asks once more whether this end's identity key is gone and removes the pin only then, as one step that no `put` comes between; one peer per side) are the only things an app supplies for keys. An app has one `PinStore` per process, for its sessions, its pairing and its status, or that step would not be one. Android Keystore keys fit without a change here.
- **`TlsSession`** sits between the transport and an `Endpoint`: the caller feeds it transport bytes and an end of transport, and opens its endpoint in `onSecure()`. Each TLS record goes to the transport as soon as it is made, so `write` waits only as long as the transport's does (see `ByteStream`). Delegated tasks run inline. A handshake that does not finish within `LinkConfig.handshakeTimeoutMs` ends with `TIMEOUT`.
- **How a session ends** (`TlsEnd`, mapped to `CloseReason`): `close_notify` is `PEER_CLOSED`; an end of stream without one after the handshake is `TLS_TRUNCATED`; a handshake or record failure is `TLS_FAILED` (the kind is on the session as `TlsFailure`, never exception text). In TLS 1.3 the client's handshake is finished before the server has checked the client certificate, so a client the server does not trust has a secure session and has written its hello before it learns it was refused. The server never reads those bytes (it fails before any application data and its endpoint never opens), and a client that gets an alert before any message from the server ends with `TLS_REFUSED`: that is how a watch learns it was unpaired. The reason says likely, not certain: `SSLEngine` tells an alert, a record it cannot read and a write that failed only by a throw, and at that moment all three read the same. A phone that cannot read its pin (`PinStore.get` throws) ends the handshake with an alert too, so the watch reads that as `TLS_REFUSED` as well (seen on the JVM's TLS, not run on Conscrypt). An end of stream with no alert is `TLS_TRUNCATED` there too, a lost connection, though a refusal whose alert was lost looks like one.
- **The alert** goes out before the transport closes. When the engine or the transport throws in the handshake or on bytes that arrived, `TlsSession` asks the engine once for what it still has to say, whatever its `handshakeStatus` is: Conscrypt reports `NOT_HANDSHAKING` while it holds the alert, where the JVM's engine reports `NEED_WRAP`. That wrap only writes bytes; it can neither make the session secure nor hide the failure. A handshake that timed out, an end of the stream and a session that is not TLS 1.3 end with no such question.

### Pairing

The watch shows `crossfog:1:<watch key hash>:<code>:<hint>` as a QR (`QrPayload`: base64url without padding, at most 110 characters, hint `rfcomm` or `tcp:<ipv4>:<port>`), the phone scans it. `PairingOffer` holds the 16-byte code in the watch's memory for `LinkConfig.pairingWindowMs` (5 minutes) and counts tries across connections: three wrong destroy the code, a right one spends it. The phone's trust manager accepts only the key hash of the QR, so a relay with another key fails the handshake.

| Message | From | Meaning |
|---|---|---|
| `pairRequest {proof}` | phone | `proof` is HMAC-SHA256 keyed with the code over the label `crossfog-pair-1`, the watch key hash and the phone key hash (`Pairing.proof`), 64 lowercase hex |
| `pairAccepted` | watch | the proof matched and the code is spent; nothing is stored yet |
| `pairRejected {reason}` | watch | `wrong_code`, `code_used`, `expired`, `too_many_tries` |
| `pairConfirm` | phone | the phone holds the watch's key hash and will commit it when the watch is done |
| `pairDone` | watch | the watch has stored the phone's key hash |

Commit points: the **watch** replaces its pin when `pairConfirm` arrives, and the **phone** when `pairDone` arrives. Until then both pin stores are untouched, so a pairing that is refused or drops before the commit leaves a working pairing working. The one window is a drop after the watch committed and before the phone did: if the phone's key is unchanged the two pins are equal to the old ones and the old pairing still works; if the phone's key is new, the watch no longer trusts the old phone and pairing again closes it. A pairing session reads frames of at most `Pairing.MAX_FRAME_BYTES` (512) because the watch accepts any peer there. Pairing messages are v1 messages: a normal session refuses them and a pairing session refuses the others (`UNEXPECTED_MESSAGE`). There is no unpair message: each app clears its own `PinStore` (and the phone its companion association), and the other end learns from the next refused handshake.

On Android (phone emulator, API 36) `KeystoreIdentityTest` and `KeystoreSessionTest` in `mobile/modules/platform/android/src/androidTest` run the pairing session and the normal session with Keystore identities. What they pinned, all as on the JVM: Keystore keys sign for TLS 1.3 (they need the `NONE` digest), a pinned session carries a route and an activity, a client the server does not pin finishes its handshake and then learns from the server's alert that it was refused (`TLS_REFUSED`; nothing from the phone is saved on the watch), a server that is not the pinned key is refused by the client before its endpoint opens, a TLS 1.2-only client is refused (the phone ends `TLS_FAILED` and closes its stream, and its alert fails the client's handshake), and Conscrypt negotiates `TLSv1.3` with one of `TLS_AES_128_GCM_SHA256`, `TLS_AES_256_GCM_SHA384`, `TLS_CHACHA20_POLY1305_SHA256`. The key hash each end computes for itself equals the one its peer derives from the certificate (both pins commit in the pairing test). `WatchTlsRefusalTest` in `watch/app/src/androidTest` (Wear OS emulator, API 37) runs a refusal each way with both ends on the watch's Conscrypt: each time the end that refuses sends an alert the other one reads, `TLS_REFUSED` on the watch and `TLS_FAILED` on the phone. Not run on a real device.

The phone's side of it in the app is `PhonePairing` in `mobile/modules/platform`: one attempt at a time over a TCP socket (`tcp:` hints only so far), which stores the pin only while nobody has cancelled it. With a pin stored it makes a new identity key only when the Keystore said there is none, and clears the pin before that; a key that is there and does not load ends the attempt with nothing changed, since a new one would replace a key the old watch still trusts. With no pin stored a key that does not load, or whose look throws, is replaced: nothing on the phone relies on it, and it would fail every pairing. A `TLS_REFUSED` never clears the pin.

The watch's side is `WatchPairing` in `watch/app` (package `link`). An attempt gets the key, asks for Wi-Fi, listens on the watch's own IPv4 address there and serves one connection at a time until the code is used, spoiled by three wrong tries or five minutes old. What it says of itself is one `PairingState`, which `PairingScreen` draws; the Link row in the watch's settings opens that screen.

- **Opening and leaving.** `PairingEffect` in `MainActivity` does both, from the route on the screen and the activity's own events, and not the screen: ambient mode takes the screen away and has to leave the code and its listener as they are. The watch face ends an attempt that runs, since Android can freeze an app that is off the screen with Wi-Fi and the port still open; how an attempt ended is still there afterwards. A leave waits for nothing, so what is stored can change after it: `WatchPairing.attemptsOver` says when an attempt has done all it will do, and the Link row reads again then.
- **The QR** has the payload with error correction L and no size asked for, which is 37 squares a side for every payload there is. `QrPlace` gives each square as many whole pixels as fit into the circle with the four white squares round the code that a scanner needs: 6 on a 384 px watch, 7 on one of 450 px. The accessibility tree has a fixed name for it and nothing of the code.
- **Strangers.** Any host on the network can connect. One that never says hello is cut after 7 s at most (handshake 4 s, hello 3 s), since the phone behind it waits 10 s for its handshake, and changes nothing on the screen. One that says hello and then stops can hold the connection for longer than that. The tries count for the code, whoever made them, so a stranger can spoil a code, and one that keeps connecting can block pairing on that network. It cannot guess the code.
- **The window** is looked at between two connections, so a code accepted in time still pairs after it. `code_used` can never be shown on the watch: it stops accepting once a code is spent.
- **Paired** means that the watch's store has returned, also when the last message is lost afterwards; the phone may then say that it failed. Leaving ends an attempt until the store is asked to write, not after.
- **The key.** With a pin stored, a key is made only when the Keystore says that there is none, and the pin is cleared before that. With no pin stored, a key that does not load is replaced (#684). With one stored it is not, as it may load the next time: the attempt ends as `KeyUnusable`, and only the second such end in a row offers to start over. That clears the pin once the user has confirmed it, and goes on as a watch with no pin does. A Keystore that throws when it is asked whether the key is there counts as a key that does not load, since from Android 12 on it does so for a broken key. A key that loads signs once before the code is shown, with or without a pin: a load does not open the key, so one that cannot sign would fail every phone instead. A pin that cannot be read is not "no pin": the attempt fails with nothing changed.
- **Another phone.** When the stored pin changes or is given up, the hand-off is to forget the old phone's address (`WatchHandOff.forgetPhone()`); the app does not connect the two yet.

## Sessions and failing items

`Sessions` builds the four sessions (`pairingWatch`, `pairingPhone`, `normalPhone`, `normalWatch`): TLS and the endpoint above it as one `SecureSession` that a `SessionDriver` drives with `onBytes`, `onTransportClosed`, `tick`, `nextDeadline` and `wake`. The endpoint is created only once the handshake is done and TLS 1.3 is confirmed; a session that ends sooner reports its TLS reason through `closedWith` and never `ready`. Each call makes a new trust manager and engine.

`LinkEvents.closedWith(CloseInfo)` is what an endpoint calls when it stops; `closed(reason, itemId)` remains and is what its default forwards to. `CloseInfo.failed` is the item a store threw on or that could not be framed (it may be the peer's); `CloseInfo.inFlight` is this end's own item that was offered and not confirmed, whatever ended the session.

`ItemLedger` keeps a queue moving past an item that fails every session, with ids and counts only (bounded, persisted through a `LedgerStore`):

- A definite local failure of an own item (`STORE_FAILED`, `UNSENDABLE_ITEM`) three times with no confirmation between gives `SetAside`: the app takes the item out of the queue without deleting it and tells the user. Where the move itself fails, each app stops offering the item at once and keeps it: the phone tells the user, the watch counts the walk among those not sent.
- An unconfirmed end with an own item in flight (timeout, closed peer, cut frame, truncated TLS: all things a weak radio does; and `CALL_FAILED`, an item too big for the memory there is, say, which may fit next time) three times with no confirmation between gives `Demoted`: `prefer(queued)` offers every other item first. The item is still retried and nothing is parked; a confirmation (`confirmed`) resets it.

The apps' queues call `prefer` with the queued ids in order and offer the id it returns.

### A receiver that will never take an item

`itemRefused {kind, id, reason}` is the receiver's answer to an item it will never take because of what the item holds (today: the watch cannot read a route's GPX). It is in version 1 without a version step because nothing is in the field yet; adding a `reason` later is a version step, since an older peer refuses a reason it does not know.

- A store or sink signals it by throwing `ItemRefusedException(reason)`. Any other throw is a failure of the store (disk, key, I/O): nothing is sent, the session closes with `STORE_FAILED` and the item is kept and retried, as before. A receiver that is merely broken must never make the sender give an item up.
- The receiver writes `itemRefused` instead of `routeSaved` / `activityStored` and the session stays open, so the other direction's item in flight is not cut.
- The sender takes it only in a ready session, for its own kind and the id outstanding; anything else is `UNEXPECTED_MESSAGE`. It ends the wait for a confirmation, calls `LinkEvents.itemRefused(Refusal)` (the item, the reason and, for a route, the revision that was offered) and sends the next item. The app answers with `ItemLedger.onRefused(item)`, which is `SetAside` at once with no count, and takes the item out of its queue without deleting it; a route only if the queued copy still has `Refusal.revision`. The endpoint does not offer the same id and revision again in the same session whatever the app did. If the app's call throws (it could not set the item aside), the session closes `STORE_FAILED` naming the item, which stays queued and is offered again next session. An app may stop offering a refused item it cannot set aside, so that the items behind it go out: the phone does so for a route after three failed tries, and its call does not throw on the third; the watch does so for a walk at the first, with no throw, and tries the move again before each offer.
- What still ends in `STORE_FAILED` every session: an item the receiver cannot store for a reason it cannot call content, and an app that cannot set a refused item aside and goes on offering it (the phone stops after three failed tries and the watch at the first, so the items behind it go out). That stays keep-and-retry (the owner's decision on #430: the watch keeps the walk), and demotion helps only when something else is queued behind it in the same direction.

## The watch's hand-off

`WatchHandOff` in `watch/app` (package `link`; nothing in the app calls it yet) decides when the watch turns Wi-Fi on, finds the phone and runs one session with it. It dials the last address that worked (`FileAddressStore`, a file beside the pin), then what discovery finds, and counts a connection only once it is `ready`, so a wrong host costs time and never the pairing. It asks whether the watch is paired before it loads the key, and never makes one. A connection that ends before `ready` loses its socket at `closedWith`, since its driver would wait up to `closeTimeoutMs` for a silent host. Discovery and the multicast lock are given back at `ready`, Wi-Fi and the wake lock at the driver's `onEnd`, not at `closedWith`. What it needs from Android is in `HandOffParts.kt` beside it.

- **What starts an attempt.** A walk that was queued (`walkSaved()`) and a new pairing (`paired()`) do, whatever the wait; `paired()` first ends one that has not met the phone. A walk saved during an attempt that never meets the phone gets none of its own; it waits for the next trigger. An opening of the app (`appOpened()`) does not while a walk is recorded, nor within the wait after the last attempt: 1 min after one that met the phone, 5 min after one that had no Wi-Fi for its whole 90 s, and after any other miss 15 s, then 1 min for the second in a row and 5 min from the third on. Meeting the phone, forgetting it, a queued walk and a new pairing set that count back, so the next miss is the first again: the first attempt for a walk is often cut short by a screen that goes dark, and openings on the way home must not make the next one wait 5 min.
- **Only in front.** `left()` ends an attempt that has no ready session, and none begins until the next `appOpened()`: a frozen app would hold Wi-Fi while its own time limits stand still. A ready session goes on and ends by itself. A walk saved or a phone paired with the app away is tried for at the next opening, whatever the wait.
- **Another phone.** `forgetPhone()` ends the running attempt and then drops the stored address, the wait and the count of misses, before any other attempt begins. So where another phone was paired, it comes before `paired()`, whose attempt it would end. The address of a session that got ready is stored also when the network is lost at that moment, and never after a stop.
- **Its log.** Each attempt of a paired watch ends with one line, `hand-off:` and then `closed` with the `CloseReason` (after a ready session), `stopped`, `left`, `network lost`, `no Wi-Fi`, the class of what was thrown, or `nothing found`. A watch that is not paired logs nothing, and one whose pin cannot be read, or that cannot tell whether its key is there, counts as not paired. A link that cannot be built is named by its class, since nobody knows then whether the watch is paired.

## JSON

`org.json`, `compileOnly` plus the real artifact in `testImplementation`. Android provides `org.json` at runtime in both apps, so no library ships, no compiler plugin is tied to a Kotlin version and no licence notice is needed; the stub in the Android SDK does not run on the JVM, hence the artifact for tests.

## Run the tests

- Phone build: `pnpm test:android` in `mobile/` (also part of `pnpm verify`).
- Watch build: `./gradlew :link:test` in `watch/` (JDK 21, `ANDROID_HOME` set). Not part of `pnpm verify`.
- Two emulators: `link/emulator-run.sh <phone-emulator> <watch-emulator>` with the serials `adb devices` gives (run `pnpm test:android` in `mobile/` once before, which generates `mobile/android`). It builds and installs the two halves (`LinkEmulatorRunTest` in `mobile/modules/platform` and in `watch/app`), joins them with `adb forward`, and has them pair (through the apps' `PhonePairing` and `WatchPairing`) and then carry one route and one walk over the real stores and Keystore keys. It exits non-zero when either half fails or it is interrupted, and removes its forwards, files and keys then too. `--installed` skips the build. Not part of `pnpm verify`; run it when the driver, a session, a store or an identity changes.

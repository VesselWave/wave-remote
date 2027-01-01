# Local webOS protocol

Notes on the local protocol Wave Remote speaks, worked out against an LG 65UT7570PUB
(webOS 24, firmware 33.31.75, then webOS 26, firmware 43.22.79). This isn't an official LG specification, and other
models and firmware may differ.

## Connection and pairing

The control channel is a WebSocket over TLS at port **3001**. If that connection
is refused, the client tries legacy unencrypted WebSockets at port **3000**.
A self-signed TV certificate is trusted on first pairing; its SHA-256 fingerprint
is persisted after successful registration and checked on later connections.
The app does not implement ThinQ's additional vendor verification exchange.

Registration sends the saved `client-key`, when available, and the signed
“LG Mobile” manifest observed in ThinQ 5.2.12500 and unchanged in 5.2.16232. First pairing uses the TV's
on-screen prompt. A successful `registered` response supplies the client key.
A rejected stored key is cleared so the next attempt can pair again.
The registration signature is public protocol data, distinct from APK signing.

Before registering, a client may send `{"type": "hello", "id": 1, "payload": {}}`.
The reply's `deviceUUID` is the UDN of the SSDP description without `uuid:`. It needs
no client key and shows nothing on the TV, so the app uses it, over the pinned
certificate, to check that a saved address still belongs to the paired TV.

## Commands and pointer socket

| Purpose | SSAP endpoint |
| --- | --- |
| Volume subscription | `ssap://audio/getVolume` |
| Input list | `ssap://tv/getExternalInputList` |
| App list | `ssap://com.webos.applicationManager/listLaunchPoints` |
| Foreground app | `ssap://com.webos.applicationManager/getForegroundAppInfo` (`appId`) |
| Playback state | `ssap://com.webos.media/getForegroundAppInfo` (`foregroundAppInfo[].playState`) |
| Play, pause | `ssap://media.controls/play`, `ssap://media.controls/pause` |
| Pointer socket | `ssap://com.webos.service.networkinput/getPointerInputSocket` |
| Type text | `ssap://com.webos.service.ime/insertText` (`text`, `replace`) |
| Enter key | `ssap://com.webos.service.ime/sendEnterKey` |
| Power state | `ssap://com.webos.service.tvpower/power/getPowerState` |
| Power off | `ssap://system/turnOff` |
| Network MAC addresses | `ssap://com.webos.service.connectionmanager/getinfo` |

`replace` in `insertText` must be a boolean. webOS 26 neither answers nor inserts
anything when it is a number. `false` inserts at the cursor and `true` replaces the
field's text. With no text field focused, the TV still reports success.

webOS has no play/pause toggle, so the combined button subscribes to the playback state and sends
the opposite command. `playState` is `playing`, `paused`, `buffering` or another player state; the
list is empty on inputs. Other clients report the endpoint on webOS 7 and later and missing on
webOS 3.5; it wasn't measured on the TV above. Without a state the button alternates.

Launch points carry `icon` (about 80 px), `largeIcon` (about 130 px) and an
`iconColor` to place them on. On webOS 24 the icon URLs are
`https://<tv>:3001/resources/<hash>/<file>.png`, served with the same
self-signed LG certificate as the control socket; plain `:3000` resets the
connection. Android's image loader rejects that certificate, so the app
downloads icons natively through the pinned certificate (only `/resources/` on
the selected TV's port 3001) and caches them by URL.

The TV provides a separate pointer socket URL. Frames contain newline-separated
fields with an empty final line, for example `type:button` with `name:UP`.
Movement uses `type:move` with `dx`, `dy`, and `down:0`; click uses `type:click`;
scroll uses `type:scroll` with `dx` and `dy`.

On the tested TV, each scroll frame represents a wheel notch regardless of the
numeric magnitude; negative `dy` scrolls down. On webOS 24 opening a new pointer socket
reset the TV cursor to the screen center; webOS 26 does the same when no other pointer socket is open. D-pad controls continue to send arrow buttons
rather than pointer movement.

webOS 26 accelerates each `move` frame per axis, in 1080p screen pixels:

| Units | 1 | 2 | 3 | 4 | 5 | 6 | 8 | 10 | 12 | 14 | 16 and more |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Pixels | 1 | 2 | 4 | 6 | 8 | 11 | 16 | 22 | 29 | 36 | about 39 |

Of `move` frames sent together only one counts; 2 ms apart, all do. Scroll and button
frames are never dropped. `PointerMotion` therefore splits travel into steps of at most
15 units, 3 ms apart. This curve wasn't measured on webOS 24.

Only one open pointer socket moves the cursor on webOS 26, normally the newest. On any other, each
`move` starts from the owner's position again, so the cursor bounces back instead of traveling. No
error is reported. An older socket works again once the newer one closes. The app therefore keeps
its pointer socket only while it is on screen, and the control socket in the background. Opening one
takes 0.1 to 0.2 s, so the app does it as soon as it is on screen and connected, not on the first touch.

With the app on screen on two phones, the cursor follows the one touched last. The TV doesn't say which
socket owns the cursor, so a finger landing on the touchpad replaces a pointer socket older than 2 s. The
new one opens before the old one closes: the cursor then stays where it is, while closing first could
centre it. Two people swiping at the same moment still compete for the one cursor.

The app does this from webOS 26 on, where `deviceOSReleaseVersion` in the `hello` reply starts with 11
(11.2.0 on the TV above). On webOS 24 (9.1.1, measured on an LG 32U850SA) every open pointer socket
moves the cursor, each from where that socket last left it, so there is nothing to take back. Opening a
socket there didn't centre the cursor, unlike on the webOS 24 firmware above. Don't use `getCurrentSWInformation` for this: its
`product_name` stayed `webOSTV 24` after the update to webOS 26, and `major_ver` differs between models.

## Discovery and wake-up

SSDP searches use `urn:lge-com:service:webos-second-screen:1`. Device descriptions
are HTTP XML and include a friendly name and, on supported TVs, `bluetoothMac`.
webOS 26 answers only multicast searches, not ones sent to the TV's own address.

Wake-on-LAN uses six `FF` bytes followed by sixteen repetitions of the target MAC,
sent three times to UDP port 9, both to the TV's saved address and broadcast targets.
Wired and Wi-Fi MACs are learned while connected.

Bluetooth wake registration calls `ssap://com.webos.service.asc/registerDevice`
with `{type: "ThinQ", address: <random locally administered phone MAC>}`.
The app advertises manufacturer ID **0x00C4**, with payload
`phoneAddr[6] | 0x07 | 0x00 | tvBtMac[6]`, and service UUID
`0000feba-0000-1000-8000-00805f9b34fb`. It advertises only; it does not scan.

On that TV, Wake-on-LAN wakes it in about four seconds. BLE alone took about seven on
webOS 24 and four on webOS 26.
Both depend on TV standby settings and supported hardware.

## Standby detection

The tested TV may keep the control socket half-open and answer pings while going
to standby. The power-state subscription reports `processing: "Request Power Off"`
before reaching `state: "Suspend"`. Both signals are used, with WebSocket keep-alive
and a silence timeout as a fallback.

The first power-state answer arrives about 20 ms after registering. On webOS 26 it is `Active` or
`Screen Saver` when the TV is on, also while it starts, and carries `Request Power Off` or
`Request Power Off Logo` in `processing` for the few seconds a switched-off TV still accepts
connections. The app shows an automatic connection as soon as the TV says it is on. With any other
answer, or none, the connection has to hold for 1.5 s first.

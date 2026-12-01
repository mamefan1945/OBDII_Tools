# CVTz50 Custom Command Flow — Reference Findings

**Status:** Reverse-engineering notes only. These findings are not an implementation specification for Nissan CVT7 diagnostics.

**Reference artifact:** CVTz50 APK decompiled in the separate private `cvt-debugging` repository. The original APK is retained there; no CVTz50 source code is copied into this project.

## Confirmed Java-side behavior

The Special Commands UI splits the entered text on semicolons, queues each non-empty command, and appends a carriage return. The custom-command worker sends queued strings through the Bluetooth service.

The worker treats `>` as the normal response terminator. It accumulates incoming response fragments, strips whitespace and NUL characters for terminator detection, and advances to the next queued command when the expected terminator is found.

A trailing `!` is a repeat marker. The queue logic retains the marked command and sends a clean copy; after the response terminator, the state machine cycles and sends it again. This continues until the command session is stopped/closed.

**Important edge case:** in the traced state-1000 path, after sending a command the worker checks whether the queue is empty. If empty, it shuts down immediately. Thus the last command in an ordinary batch is transmitted without the Java worker waiting for its response terminator. Earlier commands in a multi-command batch do wait before the next command is sent.

The worker creates a 15-second timer and restarts it as response data arrives. Message 110 reaches `gc.d()`: depending on state and the ELM327 v2.1.5 workaround preference, it either restarts the ATZ startup path, injects `TIMOUT>` into the response parser, or stops/disconnects the worker. This is not a general retry policy.

Wildcard expansion is performed by `Cvtz50Fragment.Z(String)` before the semicolon split: it recursively replaces each `*` with uppercase hexadecimal values 0–F, producing the Cartesian product for multiple wildcards.

The custom-command state-1000 path does not invoke the Java helper used in adapter-initialization states to detect a response containing `?` without `OK`. Whether another layer reports these errors remains unknown.

## Relevance to OBDII_Tools

These observations describe CVTz50's user-facing arbitrary-command queue and adapter interaction. They do **not** establish Nissan CVT7 request identifiers, ECU addressing, response payload layouts, scaling, or field offsets. They therefore do not justify changing `NissanCvt7Protocol` or enabling any unverified live-data decoding.

Potentially reusable *concepts*, if OBDII_Tools later adds a general raw-command console, are semicolon-separated command sequencing, explicit response-terminator handling, bounded response accumulation, cancellation, and timeout reporting. Those should be implemented against OBDII_Tools' own transport abstractions and tests, not by copying CVTz50 code or reproducing its final-command shutdown edge case.

For CVT7 telemetry, continue to require independently verified ECU identity, request/positive-response pairs, complete multi-frame capture, and validated field offsets/scales. Keep decoding fail-closed until those are established.


## Newly confirmed CVT7 decoder mapping and implementation

The APK's manual CVT7 profile directly links command ID 1100 to request `2101`, configures the request header as `7E1`, and uses response filter `7E9`. The Java formatter's `ic.f()` reads the response as an 83-byte-or-longer array whose indexes include the leading `61 01` bytes. It requires the adapter framing prefix `07A`, concatenates numbered ELM fragments, and applies an additional check when byte index 86 is present: that byte must be no greater than 4.

The reference formatter also reads byte index 6 as an alternate speed-related value. Its physical meaning and units are not established by the decompiled Java; OBDII Tools retains it as an unidentified raw byte only and does not convert it to speed.

The directly decoded fields now implemented in `NissanCvt7Protocol.parseLiveData()` are:

| Byte index (zero-based) | Conversion | OBDII Tools field |
|---:|---|---|
| 15 | unsigned byte | Vehicle speed (km/h) |
| 21 | unsigned byte shifted left 5 | Engine RPM |
| 24 | value × 0.045 | Gear ratio |
| 36 | value × 0.025 | Secondary pressure (MPa) |
| 37 | value − 40 | CVT fluid temperature (°C) |
| 43 | value × 0.025 | Target secondary pressure and line pressure |
| 44 | value × 0.025 | Primary pressure (MPa) |

Both target-secondary and line-pressure display values are sourced from byte 43 in the reference formatter; OBDII Tools preserves that behavior rather than inventing a separate byte offset. Other extracted bytes and derived displays are not exposed as live fields yet.

The decoder now requires the `07A` adapter prefix, a complete `6101` payload of at least 83 bytes, and valid hexadecimal framing. The reference reads byte index 86 into a separate auxiliary status value, but changes that auxiliary value to -1 when it exceeds 4; it does not reject the core 83-byte telemetry array. OBDII Tools leaves that unidentified auxiliary value unexposed and does not use it to reject the live measurements. Tests cover the supplied captured response, decoded values, truncated/unframed/negative responses, and the independent auxiliary-byte behavior.

## OBDII Tools transport improvement from the response-flow findings

The reference app accumulates fragmented adapter input until its response terminator is satisfied. OBDII Tools already has a prompt-based line reader, but both Classic Bluetooth and BLE UDS paths previously returned only the first line beginning with `62` or `7F`. That silently discarded any later indexed continuation lines. The transport paths now preserve all response lines, and `UdsResponse.parse()` strips ELM's one-hex-digit frame labels and assembles the payload in order before validating the requested DID. Tests cover indexed positive and negative responses. This is a general transport fix; it does not copy CVTz50's timeout workaround or its final-command queue shutdown behavior.

## Remaining evidence boundaries

- The CVT7 values above reproduce the reference app's implemented offsets and conversions; they are not an independent Nissan engineering specification. Validate units and behavior against a complete capture and service documentation before presenting the values as OEM-certified measurements.
- The optional byte-86 value populates a separate auxiliary status field; values above 4 invalidate that auxiliary field only. Its semantic name is still unknown.
- The wildcard expansion and 15-second timeout findings apply to CVTz50's arbitrary-command UI. OBDII Tools has no equivalent arbitrary-command queue that needs those behaviors today, so they are documented but not added to custom PID execution.
- No unidentified CVT7 bytes, hydraulic control commands, write services, or actuator routines have been implemented.


## CVT7 slip and TCM DTC reads

The CVT7 formatter `ic.f()` reads byte index 22 of the 83-byte `6101` response as a signed 8-bit value: values above 127 have 256 subtracted. CVTz50 assigns this value to its `SLIP REV` display field; the resource labels identify it as slip revolution in RPM and show a display range of ±127. OBDII Tools now exposes this as `slipRpm` with sensor provenance. This is a direct TCM value, not a subtraction of engine speed and an assumed input-shaft speed.

The CVT7 DTC state machine sends request `19022F` to the TCM at `7E1` and expects positive response `5902`. Its response parser removes the first byte after `5902` (DTC status availability mask), then reads four-byte records: the first two bytes are converted to an SAE DTC code and the following two bytes are skipped as status data. Empty and `FFFF` codes are discarded. CVTz50 uses the same SAE family-bit conversion and has Nissan-specific descriptions for P0615, P0703, P0705, P0710, P0715, P0720, P0725, P0740, P0744, P0745, P0746, P0776, P0778, P0826, P0840, P0841, P0845, P0868, U1000, P1701, P1705, P1722, P1723, P1726, P1740, P1745, P1777, and P1778.

OBDII Tools now implements the read-only `19022F` request after CVT7 identity confirmation, displays the returned CVT codes separately on the CVT Monitor screen, and does not add a TCM clear command. The parser treats `5902` with a status-availability byte and no records as a valid empty result; negative or malformed responses are reported as unreadable rather than as “no codes.”


## Car Scanner Nissan CVT speed profile comparison

The Car Scanner APK in the companion `carscanner` repository was decompiled and its LZMA/BSON profile catalogue and four profile shards were decoded. The decoded catalogue contains no 2016 Sentra B17 profile; its only Sentra entry is the older Sentra B16 2.0 profile, which does not define a CVT vehicle-speed PID. Therefore there is no direct Car Scanner B17 speed mapping to copy.

Two nearby Nissan CVT profile families provide useful candidates, but they must not be conflated:

- The Juke F15 1.6 Turbo CVT profile (and older Rogue/Murano/X-Trail profiles) defines `2101`, header `7E1`, `SBI=10`, `TP=1` (ByteSet), `DL=1`, `UN=1` (km/h), multiplier/divider 1, offset 0. Car Scanner strips the `61 01` response marker before applying `SBI`, so this reads raw response byte index 12, not byte 15.
- The 2019+ Versa N18 CVT profile defines `221101` (CVT VSP sensor), `221102` (CVT estimated VSP), and `221103` (CVT vehicle speed), all on header `7E1`, with `DL=1`, unsigned ByteSet, and raw km/h scaling (×1, ÷1, +0). The expected response address is `7E9`.

The older `2101/SBI=10` mapping is specifically unsafe to transplant to the 2016 Sentra. In the existing stationary Sentra CVT7 fixture, raw byte 12 is `0x8A` (138), while raw byte 15 is `0x00`; using the Juke mapping would therefore report 138 km/h while the car is in Park. This confirms that the Juke/Rogue/Murano profile's byte-12 mapping is not the Sentra CVT7 mapping. The current byte-15 live decoder is left unchanged.

The Versa N18 `221101`–`221103` mappings are a better read-only lead, but that profile is still not a 2016 Sentra profile and the user's prior scans contain no recorded tests of these DIDs. Deep Scan now probes them on the identified Sentra TCM at `7E1` after entering session `10C0`, then sends `1081` to restore the default session. It records the raw `62 11 01`, `62 11 02`, and `62 11 03` responses and shows the profile's one-byte km/h interpretation as a candidate only. These candidate values are not fed into live speed or the dashboard until they are confirmed on the Sentra and compared against GPS/road speed.

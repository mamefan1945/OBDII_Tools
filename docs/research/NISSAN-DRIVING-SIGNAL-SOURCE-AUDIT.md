# Nissan driving-signal acquisition: source audit and next steps

**Vehicle target:** 2016 Nissan Sentra, CVT7  
**Reference sources:** the decompiled Car Scanner 2.2.53 repository and the decompiled CVTz50 APK repository.  
**Purpose:** identify useful vehicle-side speed, wheel-speed, braking, and steering signals without transplanting mappings from a different Nissan model or transmitting write/actuator commands.

## Executive result

The reference apps provide useful evidence, but neither supplies a verified 2016 Sentra definition for individual wheel speeds, brake pressure/switch, or steering angle/rate.

- **Car Scanner** contains a cross-model Nissan ECU catalogue with request/response CAN-ID pairs and a small set of ECU-identification requests. Its extracted profile catalogue includes several Nissan speed candidates, but not a 2016 Sentra B17 CVT profile with a proven speed decoder.
- **CVTz50** contains a useful Nissan CVT7 monitor implementation at TCM request 7E1 / response 7E9. Its monitor is transmission-focused; it does not provide a verified ABS wheel-speed, brake, or steering decoder.
- **OBDII Tools already implements** the CVT7 2101 decoder, standard OBD-II PID 0D speed, candidate engine/TCM Mode 22 speed probes, CVT DTC reads, deterioration counter, and a Nissan Mode 21 raw identifier scan.
- **New Deep Scan coverage:** the app now includes targeted Nissan chassis/braking ECU identification candidates sourced from Car Scanner's explicit address table. The additional addresses are candidates only; they are not treated as detected modules or as evidence that a particular signal exists.

## 1. Car Scanner findings

### Nissan ECU address catalogue

The decompiled `NissanCANECU.cs` contains 69 request/response pairs across Nissan vehicle families. Relevant entries include:

| Request | Response | Car Scanner catalogue label | Relevance |
|---|---|---|---|
| 740 | 760 | ABS | Wheel-speed/brake-control module candidate |
| 73F | 761 | Vehicle stability control | Wheel-speed, yaw/stability and brake-status candidate |
| 723 | 735 | Intelligent brake assist | Braking-related module candidate |
| 70E | 70F | e-ACT brake controller | Brake-control candidate; may be absent on conventional Sentra |
| 7B0 | 7B8 | Electronically controlled brake system | Brake-control candidate; may be absent on conventional Sentra |
| 701 | 721 | Four wheel active steering | Steering-related catalogue entry, but not a Sentra-specific claim |
| 798 | 794 | Active steering (DAST1) | Model-dependent steering module |
| 781 | 7C2 | Active steering (DAST2) | Model-dependent steering module |
| 742 | 762 | Active steering (DAST3) | Model-dependent steering module |
| 753 | 773 | Active steering (HICAS) | Model-dependent steering module |

These are generic Nissan catalogue entries. They are not a list of ECUs guaranteed to exist on a 2016 Sentra.

### Nissan ECU identification behavior

The constructor configures Nissan ECUs for protocol 6 and a diagnostic session command `10C0`. Its read-identification commands include:

- `2183` — Nissan ECU identification block, decoded into spare-parts number, diagnostic identification, supplier, hardware, software, edition, calibration and manufacturer fields.
- `22F150`, `22F18A`, `22F18B` — additional identification reads.
- `2181`, `2183`, `2110`, `21FE`, `22F1A0`, `22F190`, `22F18A`, `22F194`, `22F195`, `22F191` are included in the generic identification DID set.

The source also lists DTC read commands. Clear-DTC commands are present in the reference app but are explicitly excluded from OBDII Tools discovery.

### Signal definitions and speed candidates

The extracted Car Scanner profile catalogue previously examined contains:

- A Juke F15 / older Rogue-Murano-X-Trail CVT `2101` profile using response byte index 12 after stripping `61 01`.
- A 2019+ Versa N18 CVT profile with `221101`, `221102`, and `221103` speed fields.
- A 2016 Sentra B17 profile was not present in the decoded catalogue.

The Juke/Rogue byte-12 mapping is specifically unsafe on the 2016 Sentra: the captured stationary Sentra response has byte 12 = `0x8A` and byte 15 = `0x00`. The byte-12 mapping would incorrectly report 138 km/h while stationary. OBDII Tools therefore retains the existing Sentra CVT7 byte-15 mapping.

The Versa Mode 22 values remain candidates only. They must not be used as live speed until raw responses are obtained from this Sentra and validated against independently timestamped speed references.

**Important boundary:** the Nissan ECU address/identification source does not itself supply a verified wheel-speed, brake-pressure, brake-switch, or steering-angle decoder for the Sentra. An ECU name or address is not a sensor definition.

## 2. CVTz50 findings

The decompiled CVTz50 app has a manual Nissan CVT7 profile (profile type 40). The Java command mapper uses:

| Purpose | Request |
|---|---|
| Enter diagnostic session | `10C0` |
| CVT live monitor | `2101` |
| Other read-only CVT queries | `2102`, `2110`, `2111`, `211X`, `2103` |
| Read CVT DTCs | `19022F` |
| Restore default session | `1081` |

The monitor state machine for profile type 40 uses the single `2101` response for its primary live-data display. The app's formatter decodes CVT-specific values including speed, engine RPM, signed slip RPM, ratio, pressure, fluid temperature, accelerator input and a G-force field.

The CVTz50 G-force field is transmission-monitor telemetry from that app's decoder; it is not evidence of steering angle, brake pressure, or wheel-specific speed. It must not be relabeled as any of those.

The APK also embeds clear-DTC, deterioration-reset, brake-level adjustment and other service/write operations. OBDII Tools discovery must remain read-only and must not replay those sequences.

## 3. Existing OBDII Tools functionality

At the current baseline, OBDII Tools already has:

- Nissan CVT7 live polling at 7E1 → 7E9 using `2101`.
- CVT speed from byte 15, engine RPM, signed slip RPM, pressure and temperature fields.
- Standard OBD-II PID 0D vehicle speed as an independent source.
- Raw candidate probes for Nissan engine ECU `221102` and `2212A1`.
- Raw candidate probes for TCM `221101`, `221102`, and `221103`.
- Nissan Mode 21 local-identifier discovery, preserving raw responses rather than inventing decoders.
- Read-only CVT DTC retrieval using `19022F`.

The prior 2016 Sentra session export had more CVT speed samples than standard OBD speed samples. That establishes a difference in sample availability, not accuracy. Speed validation still requires timestamp-aligned observations and independent road-speed references.

## 4. Change made in this revision

Deep Scan now includes these extra Nissan chassis/braking request/response candidates from Car Scanner's table:

- `73F → 761` Vehicle stability control
- `723 → 735` Intelligent brake assist
- `70E → 70F` e-ACT brake controller
- `7B0 → 7B8` Electronically controlled brake system

The existing `740 → 760` ABS candidate remains.

For VIN-confirmed Nissan vehicles, these candidates receive targeted read-only identification probes. For the four newly added optional candidates (73F, 723, 70E and 7B0), if a candidate did not respond during generic ECU discovery, Deep Scan skips the broad Mode 01 bitmap sweep and proceeds to the bounded identity reads instead. The pre-existing 740 ABS behavior is preserved. A response or part number is evidence of a responding module, not proof that it exposes a requested sensor.

## 5. Next validation on the actual Sentra

After running Deep Scan with the VEEPEAK adapter connected to the 2016 Sentra, inspect:

1. Which of 740, 73F, 723, 70E and 7B0 actually respond.
2. Their F187 part numbers and Nissan 2183 identification blocks.
3. Whether the module's read-only Mode 21 identifiers return positive responses.
4. Whether Car Scanner or CVTz50 has a matching, explicit decoder for any returned identifier. Do not infer a field from changing bytes alone.
5. For speed, compare CVT byte 15, engine ECU candidates, TCM Mode 22 candidates, standard PID 0D and GPS only when their capture timestamps are close enough to represent the same instant.

A signal should be promoted to a live decoder only after the ECU identity, request/response, payload length, byte offset, scaling, units and plausible behavior are established. For wheel speeds, require four distinct channels and verify they respond consistently during straight-line travel and turning. For braking, distinguish a switch/status bit from pressure. For steering, distinguish angle from rate and confirm direction/zero behavior.

## Evidence boundary

This audit is based on static analysis of the identified APK builds and existing OBDII Tools captures. It does not prove which optional modules are installed in this particular Sentra, nor does it establish undocumented sensor semantics. The next vehicle capture is needed to answer those questions. No speculative signal decoder has been added.

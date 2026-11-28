# 2016 Mazda CX-5 compatibility notes

## Confirmed baseline

The standard OBD-II path is compatible in principle with a 2016 North-American CX-5:

- The vehicle has a diagnostic connector intended for diagnostic equipment.
- The CX-5 service information describes separate high-speed CAN (HS-CAN) and mid-speed CAN (MS-CAN) networks.
- The HS-CAN network includes the PCM, DSC hydraulic/control module, automatic-transmission TCM (when fitted), front body control module, AWD control module (when fitted), EPS, SAS, instrument cluster and start-stop unit.
- The MS-CAN network includes the rear body control module, blind-spot modules (when fitted), climate control and audio-related modules.
- The instrument cluster connects the HS-CAN and MS-CAN networks.

References:
- Mazda CX-5 service-manual network description: https://www.mcx5.org/multiplex_communication_system-1170.html
- Mazda CX-5 CAN architecture: https://www.mcx5.org/controller_area_network_can_system-1163.html
- 2016 CX-5 owner's manual diagnostic-connector warning: https://www.mazdausa.com/siteassets/pdf/owners-optimized/2016/cx5/2016-cx-5-owners-manual.pdf

## Deep Scan coverage

The application currently probes 11-bit request IDs 0x700–0x77F and 0x7E0–0x7E7. The latter includes the standardized physical OBD request address 0x7E0 used for the engine/PCM in common ISO 15765-4 addressing.

ECU discovery now tries:
1. UDS default-session request 10 01.
2. If no UDS response is received, standard OBD Mode 01 PID-support request 01 00.

A positive UDS 50 01 or OBD 41 00 response is recorded. A service-specific negative response is also recorded as evidence that a controller responded, but is not treated as proof that the requested service is supported.

For each discovered ECU, Deep Scan queries Mode 01 support and attempts UDS DID F190 (VIN). The VIN is displayed only if the positive response contains a valid 17-character VIN.

## Mazda-specific data: research leads, not yet enabled

A community-maintained CX-5 parameter catalogue lists Mode 22 DID 0202 (DTC count) and DID F43C (catalyst temperature) as supported for some 2016 CX-5 configurations, with the engine at 0x7E0. These are useful candidates for later read-only probing, not yet verified against this vehicle or every engine calibration.

Reference: https://pelican.clutch.engineering/cars/mazda/cx-5/parameters

No Mazda-specific value is decoded or presented until a real response has been captured and its byte layout, scaling, units and applicability are verified.

## Read-only Mazda automatic-transmission probe

Deep Scan includes a user-invoked probe for the 2016 CX-5 automatic TCM at request ID 0x7E1. It reads two Mode 22 / UDS ReadDataByIdentifier values and performs no writes:

- DID 1E12: selected transmission gear. The parameter catalogue lists the TCM request/response pair as 7E1 to 7E9 and marks 2016 supported. On this vehicle, raw values 46, 3C, and 32 were observed in Park, Reverse, and Neutral respectively; 01 and 02 were observed in forward gears 1 and 2. Values 03–06 are decoded as forward gears based on the catalogue, but have not all been independently tested.
- DID 1E1C: transmission-fluid temperature. The catalogue lists 7E1 to 7E9, a signed 16-bit value divided by 16 to obtain °C, and marks 2016–2026 confirmed.

The decoder validates the positive response service and matching DID before displaying a value. Unsupported, malformed, or absent values remain unavailable. This probe is user-invoked rather than automatically sent to every vehicle.

Reference: https://pelican.clutch.engineering/cars/mazda/cx-5/parameters

## First real-vehicle validation (2026-11-17)

On-vehicle tests on the user's 2016 Mazda CX-5 automatic have established:

- The TCM probe receives a read-only response at request ID 0x7E1 (the app identifies the controller as the Mazda 6-speed automatic TCM).
- DID 1E1C has returned transmission-fluid temperatures of 38.6 °C (101.4 °F) and 43.3 °C (109.9 °F) on separate tests. These changing, plausible live readings support the 0x7E1 request path, positive response handling, and temperature conversion on this vehicle.
- DID 1E12 displayed selected gear "1" while the selector was in Drive.
- In manual mode, the user can select first and second gear, and the scan correspondingly displays "1" and "2". This is strong vehicle-specific confirmation that DID 1E12 reports the selected forward gear and that the current 1–6 numeric decoder is correct for at least gears 1 and 2 on this vehicle.
- Park, Reverse, and Neutral were subsequently confirmed by the user from raw DID 1E12 readings: 46 = P, 3C = R, and 32 = N. The app decoder now displays these selector states. The catalogue's proposed values 50, 60, and 70 are not used.
- Raw request/response bytes and ISO-TP framing have not yet been captured for independent payload-level verification.

Vehicle-specific confirmation currently covers the TCM response path, temperature display/conversion, selector states P/R/N, and selected forward gears 1 and 2. Gears 3–6 are decoded using the catalogue mapping but have not all been independently tested. This does not establish support for every 2016 CX-5 calibration, other Mazda model years, or other TCM data identifiers.


## Bounded TCM DID discovery

Deep Scan now offers a separate, user-invoked read-only Mode 22 discovery pass against request address 0x7E1. It probes a short, explicit catalogue-derived candidate list rather than sweeping the 16-bit DID space. Every candidate is reported as a positive response (raw bytes only), a negative response with NRC, no data, adapter error, malformed response, or no response. No candidate other than the two vehicle-verified baseline DIDs is decoded automatically.

Candidates:
- 1E12 and 1E1C: already confirmed on this vehicle.
- DD01: transmission odometer; catalogue marks 2013–2025 as tester-needed and 2026 as supported, so 2016 remains unverified.
- 1674, 1E3F, 11B3, 11BD, and 163A: cross-year catalogue leads, not established as supported on the 2016 calibration. They are exploratory probes only.

The Mazda service manual documents useful TCM DataLogger signals including GEAR_RA, TSS, OSS, LOCK_UP, LINEDES, OP_SW1–OP_SW4, SS1–SS4, SSLU and SSP. These names are not DID assignments. The app must not infer a UDS DID from a service-manual PID name. A positive raw DID response must be captured and independently correlated before a decoder is added.

References:
- Mazda CX-5 TCM PID/Data Monitor Inspection: https://www.mcx5.org/on_board_diagnostic_system_pid_data_monitor_inspection_fw6_a_el_fw6_ax_el_-1171.html
- Mazda CX-5 parameter catalogue (per-DID module, year applicability and response layout): https://pelican.clutch.engineering/cars/mazda/cx-5/parameters

## Latest Deep Scan validation (2026-11-28)

A subsequent scan on the same 2016 CX-5 reported:

- VIN retrieval succeeded through the shared connection VIN reader. The application now records whether the selected source was Mode 09 PID 02 or UDS DID F190 instead of describing both as an undifferentiated fallback path.
- TCM request address 0x7E1 returned positive responses for DID 1E12 and DID 1E1C. The captured temperature response 62 1E 1C 05 43 decodes to 84.1875 °C using the catalogue's unsigned 16-bit / 16 scale. This is a further live observation, not proof of every TCM DID.
- Candidate DIDs 1674, 1E3F, 11B3, 11BD, 163A and DD01 returned NRC 0x31 (Request Out Of Range) in this scan. They remain unsupported on this captured vehicle/configuration; this is not a transport failure.
- The Mode 01 support maps and positive responses include additional standard PIDs. The application adds decoders for PID 32 (EVAP vapor pressure), PID 34 (O2 sensor 1 equivalence ratio; voltage bytes remain in raw capture), and PID 51 (state-encoded fuel type). PID 01, 02, 03, 20, 40, 41 and 55 are deliberately retained as raw candidates until structured decoders can represent their multi-byte status/bit-field semantics without flattening them into misleading scalar values.
- Several responding addresses in the 0x720–0x77F range were previously assigned Ford/Nissan/Toyota labels from address-only lookup tables. Those labels are not valid vehicle-specific identity evidence and have been removed. A positive response establishes that a controller responded to the probe; it does not establish its manufacturer or module function. A UDS F190 VIN is vehicle-level identity and does not, by itself, identify the ECU.

Mode 01 definitions were checked against SAE J1979 PID references. See:
- SAE J1979 PID tables: https://www.autonerdz.com/yabbfiles/Attachments/1979v3.pdf
- OBD-II PID reference and formulas: https://www.dashlogic.com/docs/technical/obdii_pids

## Important limits

- This is not yet a complete Mazda M-MDS replacement or a guarantee of access to every module.
- The current scan uses 11-bit CAN requests on the adapter's active CAN channel. It does not switch physical CAN networks, access extra diagnostic connector pins, or implement Mazda's complete module-discovery procedure.
- Because the CX-5 has HS-CAN and MS-CAN segments, access to some MS-CAN modules may depend on the vehicle gateway and the adapter's electrical/network capabilities.
- ECU addresses are not assigned Mazda module identities unless confirmed by vehicle-specific evidence.
- Engine, transmission, AWD, driver-assistance and equipment variants can change which modules and data identifiers are present.
- No actuator tests, resets, coding, programming, security access or clearing operations are part of this scan.

## Vehicle validation still required

A real scan on the 2016 CX-5 should capture:
- Adapter make/model and supported CAN pins/network access.
- Protocol selected by ELM auto-detection.
- Raw request and response for the TCM temperature DID and gear DID, including ISO-TP framing, especially for DID 1E12 in P, R and N and in forward gears 3–6.
- VIN and any available ECU identification values.
- Supported Mode 01 bitmasks and raw responses for candidate Mode 22 DIDs.

Only after those captures should Mazda-specific decoders or module labels be promoted from research candidates to confirmed support.

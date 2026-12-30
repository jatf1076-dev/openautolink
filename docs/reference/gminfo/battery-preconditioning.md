# Battery Preconditioning / Fast Charge Prep — GM AAOS

Reverse-engineered from the GM Energy HMI app (`com.gm.hmi.energy`, v182.7.0) to
scope whether OpenAutoLink can trigger **battery preconditioning** ("Fast Charge
Prep" / "BEV Heat") on a GM EV. Reference only — no GM code is copied.

## What preconditioning is

Before a DC fast charge, the vehicle warms (or cools) the HV battery to its
optimal temperature so it can accept higher charge rates. The GM app exposes it
as "Fast Charge Prep" and surfaces an estimated energy (kWh) and time (min) to
reach target.

## How the GM app triggers it

Two mechanisms exist in the decompiled app. **Both require privileged/signature
access that a Play-Console–installed app (OAL) does not receive.**

### 1. uProtocol / uBus RPC (the path the shipping UI uses)

```
ChargeActionViewModel.startBatteryConditioning()
  -> StartBatteryConditioningUseCase
  -> FastChargePrepGateway.startBatteryConditioning()
  -> UltifiServiceRequestor.executeBatteryPreconditioningRequest("StartBatteryPreconditioning")
```

- Service entity: `app.iv_bev`, version `1`
- Methods: `StartBatteryPreconditioning` / `StopBatteryPreconditioning`
- Payload: `google.protobuf.Empty`
- Requires: `gm.ultifi.permission.ACCESS_IV_BEV_SERVICE`, `ultifi.permission.ACCESS_UBUS`,
  and the app must be registered on the uBus at `permissionLevel = 4`.

A richer "BEV Heat" variant lives on the battery service
(`energy.high_voltage.battery` v1), whose `StartBatteryPreconditioning` takes a
`DestinationDetails { distance_to_destination (km), duration_to_arrival (min),
optional power_level (kW of EVSE) }`. The charging-service copies of these
methods are marked `deprecated = true` ("Change for BEV heat").

### 2. GM VHAL vendor request property

The app also models a `HighVoltageDCFastChargeSoonRequest` written through a
property handler. Value semantics:

| Name | Value |
|------|-------|
| `NO_ACTION` | 0 |
| `OFF` | 1 |
| `ON` | 2 |

GM's vendor VHAL bridges this to mechanism (1) internally. Vendor property
**writes** normally require `android.car.permission.CAR_VENDOR_EXTENSION`
(signature|privileged).

Concrete property IDs from the decompiled app (both GM VENDOR properties, group
nibble `0x2`):

| Purpose | Field | Default propId |
|---------|-------|----------------|
| Request (write) | `HighVoltageDCFastChargeSoonRequest` | `557846907` = `0x2140117B` |
| Status (read) | `HighVoltageBatteryPreconditioningStatus` | `557846912` = `0x21401180` |

These are seeded into `ChargePrepController` as the first write candidate and the
status read ID. Being in the `0x2…` vendor group, a write almost certainly needs
`CAR_VENDOR_EXTENSION` — `probe()` confirms visibility/writability on the vehicle.

## Status read-back

- Topic: `battery#BatteryPreconditioning`
- Message: `estimated_energy_to_complete` (kWh), `estimated_time_to_complete` (min),
  `status`, `is_invalid`.
- `BatteryPreconditioningStatus` enum: `PS_UNSPECIFIED`, `PS_INACTIVE`,
  `PS_ACTIVE`, `PS_PERFORMANCE_LIMITED`, `PS_BATTERY_AT_TARGET`, `PS_DISABLED`.

## Implication for OpenAutoLink

OAL talks to the car through `CarPropertyManager` with **normal** `CAR_ENERGY`-class
permissions (see `VehicleDataForwarderImpl`). It holds neither the uBus signature
permissions nor `CAR_VENDOR_EXTENSION`. So the **only** trigger path reachable
without privileged access is a *writable* charge-prep VHAL property — **if** a
given vehicle's VHAL exposes one at an access level OAL is actually granted.

Whether any specific vehicle (e.g. a 2027 Bolt) does is an empirical question.
`ChargePrepController.probe()` answers it on the real car by enumerating every
property OAL can see and flagging writable energy/vendor candidates, rather than
assuming. The numeric ID of the charge-soon request property is not exposed in
the decompiled app (GM strips VHAL field names), so confirmed IDs are filled into
`ChargePrepController.CANDIDATE_REQUEST_PROPERTY_IDS` as they are identified.

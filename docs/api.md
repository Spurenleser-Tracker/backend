# API and telemetry

[Backend README](../README.md)

## HTTP API

JSON requests use `Content-Type: application/json`. Authenticated requests use
`Authorization: Bearer <token>`. User tokens start with `usr_` and device
tokens start with `dev_`. The database stores these random secrets as
SHA-256 hashes. The API checks the 24-hour session expiry on each request. Passwords use bcrypt cost 12 and must be
12–72 bytes. Email addresses are normalized to lowercase.

| Method and path | Credentials | Request/result |
|---|---|---|
| `GET /healthz` | None | Process liveness |
| `GET /readyz` | None | Database connectivity |
| `POST /v1/auth/register` | None | `{ "email": "...", "password": "..." }` → `user_id` |
| `POST /v1/auth/login` | None | Same body → `access_token`, `expires_at`, `user_id` |
| `POST /v1/auth/logout` | User | Revokes this session, 204 |
| `GET /v1/devices?after=...` | User | Own devices, up to 100; `next_cursor` goes into `after` |
| `POST /v1/device/register` | Board-generated device token | `{ "device_id": "<12hex>", "claim_code": "claim_<32hex>" }` → `device_id`, `claimed`; idempotent, conflict-safe initial registration |
| `GET /v1/devices/external/models` | User | [External tracker catalog](external-trackers.md), availability, identification SMS and manuals |
| `POST /v1/devices/external` | User | `{ "model": "FMC920", "imei": "123456789012345", "name": "Car" }` returns the owner’s device, TCP destination and setup messages |
| `POST /v1/devices/claim` | User | `{ "device_id": "...", "claim_code": "...", "name": "..." }` |
| `POST /v1/devices/{id}/name` | Owner | `{ "name": "..." }` returns updated device metadata |
| `POST /v1/telemetry` | Device | `{ "events": [...] }` → `accepted` event IDs |
| `GET /v1/devices/{id}/position` | Owner | Latest valid position by event time, 404 if absent |
| `GET /v1/devices/{id}/history` | Owner | Position events and `next_cursor` |
| `POST /v1/auth/google/challenge`, `POST /v1/auth/google` | None | Google challenge and ID-token exchange |
| `POST /v1/auth/password` | User | Changes password and replaces existing sessions |
| `POST /v1/devices/challenge`, `POST /v1/devices/claim-bluetooth` | User | Bluetooth claim challenge and proof |
| `DELETE /v1/devices/{id}` | Owner | Revokes the device and purges its data |
| `GET /v1/devices/{id}/battery` | Owner | Latest battery telemetry |
| `GET /v1/devices/{id}/diagnostics?limit=100` | Owner | Recent device diagnostics |
| `GET /v1/devices/{id}/sms` | Owner | Received SMS, with pagination |
| `GET /v1/devices/{id}/commands`, `POST /v1/devices/{id}/commands` | Owner | Reads commands and confirmed settings, or queues a command |
| `GET /v1/profiles`, `POST /v1/profiles` | Owner | Lists the account's timing profiles, or creates one |
| `PUT /v1/profiles/{id}`, `DELETE /v1/profiles/{id}` | Owner | Updates or deletes a timing profile |
| `POST /v1/devices/{id}/profile` | Owner | Queues the profile's timing as one `SET` command |
| `GET /v1/device/commands/next` | Device | Oldest queued command, or 204 |
| `POST /v1/device/commands/{id}/result` | Device | Command acknowledgement |
| `POST /v1/device/firmware/check` | Device | OTA manifest, or 204 |
| `GET /v1/device/firmware/{sha256}/image` | Device | OTA application binary |

History requires RFC3339 `from` and `to` (inclusive/exclusive), with a maximum
31-day range. `limit` defaults to 500, maximum 1000. Pass `next_cursor` as
`cursor` and keep the original range for subsequent pages. Ordering is
`recorded_at, boot, seq`, with keyset pagination. History reflects current data on each
request. Re-read the affected time range when backfilled events fall before
an already-read cursor. Unknown and foreign devices both return 404.

MongoDB tracks up to 30 authentication attempts per client IP and 10 per
normalized email in each five-minute window. Claims allow 20 attempts per user
per window. With `TRUSTED_PROXY_IP` set, only that proxy can provide the
client IP. Each API process permits four concurrent password hashes and
returns 503 when all slots are occupied.

## Firmware event contract

The request carries the firmware journal fields.

```json
{
  "events": [{
    "v": 1,
    "device": "000000000001",
    "boot": "0123456789abcdef0123456789abcdef",
    "seq": 1,
    "uptime_ms": 10000,
    "utc": "20261203123456.000",
    "source": "gnss",
    "type": "position",
    "data": {"latitude": 50.0, "longitude": 20.0, "speed_kmh": 12.5, "valid": true}
  }]
}
```

Coordinates above are synthetic. UTC accepts the modem's compact format and
RFC3339. It is nullable for non-position events, such as boot records. Position
events require valid coordinates and time. Timestamps are stored in UTC at
millisecond precision. The API rejects points more than five minutes in the future.
The original canonical event content is fingerprinted before normalization.
Additional telemetry goes in `data` (up to 8 KiB). Batches contain 1–100
events and fit within 256 KiB. Sequence and uptime use nonnegative signed 64-bit values.

The unique event identity is `(device, boot, seq)`, stored as `_id`. Repeating
identical data returns the same acknowledgement. Reusing an identity with
different content returns 409. Object key order and JSON whitespace do not
affect comparison. Timestamp strings must stay identical on retry. The API
validates all events before writing. Storage uses ordered bulk upserts in a
transaction, journaled majority write concern and majority reads. An identity conflict rolls back the batch.
Retry transient failures and uncertain commit responses with the same event identities.
A 409 requires investigating the conflicting event.

`accepted` lists the exact event IDs the API acknowledged. The API queries the
latest position from the indexed event journal and orders historical uploads
by event time.

## Parking in history

Add `parking=1` on the first page to receive a `parking` array for the
entire requested range and view. Subsequent pages omit the summary.
Each spot has `latitude`, `longitude`, `visit_count`, `total_ms` and
chronological `visits` with `event_id` (last position), `from`, `to` and
`duration_ms`. Resolve IDs after loading all pages. Stops shorter than
three minutes are excluded. When the start is unavailable, `from`, duration
and spot total are null. Visits within 30 m of a spot's first visit share
its marker. The first matching spot wins.

## T-Call history

Once the device reports board ID `lilygo_t_call_a7670_v1_0`, the server
retains uploaded positions and smooths history at read time. Add `view=raw`
to each history request for the original stored positions. Points discarded
by earlier compaction or by the device cannot be recovered. The latest
position endpoint continues to return the latest stored event.

The default history view represents a stop with its first and last events
at the median center of the initial three-minute window. Both endpoints
must fall within 30 m. At least 80% of fixes must be within 30 m, relaxed
to 40 m for windows with at least ten fixes and at least five HDOP values
of 1.5 or higher. The final event
references the first via `stop.first`. Short excursions that return within
40 m are folded into the stop. Sustained departures, outward progress and
repeated fixes beyond 100 m preserve the route. An unconfirmed departure
at the end of the range remains visible. Gaps over 15 minutes break a stop
unless an existing compaction marker links the endpoints. Select the same
time range and view for each page. The filter only uses observations in
that range, so clipping a stop may change its classification.

## Battery telemetry

`GET /v1/devices/{device}/battery` returns the latest battery event for the owner
(404 if absent or not owned). It exposes `battery_mv`, `battery_percent` (-1 when unknown), `cycle_seconds`, `fix`,
`recorded_at` and `received_at`. Battery
events without a GPS fix or UTC are stored and deduplicated by the existing
telemetry identity. Positions also retain these fields in their data object.

## Device diagnostics

`GET /v1/devices/{device}/diagnostics?limit=100` returns an `events` array with recent
`boot`, `diagnostics`, `power_change`, `upload_status` and `modem_recovery`
events for the owner. The API orders events by receive time, newest first.
The limit accepts 1 through 100 and defaults to 100. Firmware 0.9.0 can report
reset reasons, GNSS search duration, modem errors and queue size.

Claiming, commands and settings are covered in [accounts and devices](accounts-and-devices.md).
Firmware endpoints are covered in [the OTA API guide](../firmware/README.md#device-api).


## Operator catalog and device connectivity

`GET /v1/operators` is public and returns `version`, `verified_at` and `profiles`.
Each profile has a stable `id`, ISO country code, name, APN, username, password,
source URL and note. Optional `notes` contains localized `en`, `ru`, `uk`, and `de`
notes; `note` remains the legacy fallback. Empty credentials mean clear previous values. The shared
catalog lives in `src/main/resources/operators.json`. Version `2026-12-09.3`
contains 88 selected internet profiles across all 27 EU countries and Ukraine,
including the original Polish profile IDs. This is not an exhaustive MVNO list.
New profiles use the public-domain GNOME mobile-broadband-provider-info database
or the operator page linked in each profile. Retired brands, MMS, IPv6-only and
private enterprise profiles are excluded; prepaid and SIM-specific variants are
labelled. `verified_at` records the catalog review date, not a successful radio
connection test for every SIM or tariff. Profiles citing GNOME are explicitly
marked as such; they have not all been independently confirmed by the operator.
Web and Android fetch this same endpoint, so catalog updates need no APK release.
Set
`OPERATOR_CATALOG=file:/path/operators.json` to use an external file. The API
validates and reads it on startup; restart after changing it. Never add private
SIM-specific credentials to this public catalog. Roaming is a separate user choice.

Device responses include `connectivity` (`online`, `offline`, `never_seen`),
`last_seen_at`, `expected_send_seconds`, `offline_after` and `tracking_mode`.
Authenticated requests from a claimed device update last contact, including
command polls without telemetry. User/browser requests do not. Existing devices
without this field fall back to their last event receipt time.
The newest recorded battery/position event supplies `send_seconds`, falling back
to `cycle_seconds`; intervals must be positive whole seconds at most 86400.
Offline begins after three intervals without contact, or one hour if unknown.
The server clock drives the calculation; GPS point age is independent. A tracker
with no contact is `never_seen`. Recent contact does not prove a continuous
connection, and an API connection failure is not proof of device shutdown.

Non-position events with syntactically valid timestamps more than five minutes
in the future are retained with `recorded_at: null`, `clock_valid: false` and
`reported_utc` containing the original value. `received_at` remains the server
receipt time. Their identity hash uses the original envelope, so retries remain
idempotent. Future GPS positions are still rejected. This keeps an incorrect
modem clock in queued diagnostics from blocking subsequent telemetry.

## Timing profiles

A timing profile is a named set of the eight firmware timing values (`ext_record`,
`ext_moving_record`, `ext_send`, `bat_record`, `bat_send_every`, `low_record`,
`low_send_every`, `low_battery`), stored per account in the `profiles` collection.
The first `GET /v1/profiles` of an account creates two profiles, Work and Live Tracking.
The external settings 5/2/30 select Live Tracking on firmware 0.13.7 and later.
It samples every second between exchanges and uploads after four fresh fixes
or a 30 s sampling timeout. Older firmware uses the literal timing values. Battery settings match the former Debug preset. Listing or
applying profiles upgrades the original unedited Debug preset in place.
Existing devices retain their settings until the owner applies the profile.
The owner may edit or delete either preset. `POST` and `PUT` take
`{"name": "...", "timing": {...}}` with every value an integer in the firmware range,
otherwise 400 `invalid_profile`. An account keeps at most 32 profiles.

`POST /v1/devices/{id}/profile` with `{"profile_id": "..."}` queues
`SET EXT_RECORD ... LOW_BATTERY ...` like a command and records the profile on the
device as `profile`. The tracker applies it at its next upload and returns a fresh
settings snapshot, which includes the timing values.


## Live updates

Connect to `/v1/live` with WebSocket over HTTPS. Send the first message within
10 seconds as `{"type":"authenticate","token":"<user access token>"}`. Tokens
must stay out of URLs. Device credentials cannot subscribe.

The server replies with `{"type":"ready"}`. Fetch the current state through
REST on every `ready`, including after reconnecting. The server sends
`{"type":"changed"}` after successful telemetry uploads, device exchanges,
commands, device changes and profile changes for that account. Fetch the
active views again when this message arrives. Notifications can be coalesced
within 250 ms and carry no telemetry or credentials. Existing REST ownership
checks still apply to every read.

The server sends `{"type":"heartbeat"}` at least every 20 seconds while idle.
Clients reconnect with backoff and refresh their state after reconnecting.
They should treat 45 seconds without messages as a broken connection. The
server rechecks session expiry and revocation before notifications and on
heartbeats. Close code 4401 requires signing in again.

The API allows eight sockets per account and 128 sockets per instance. Browser
origins come from the comma-separated `WS_ALLOWED_ORIGINS` setting, which
defaults to the public tracker origin and local Vite development origins.
Native clients authenticate with the same first message. Caddy forwards the
WebSocket upgrade on the existing `/v1/*` route.

Notifications currently work within one API process, matching the homelab
deployment. Multiple API replicas would need a shared event channel. WebSocket
does not change how often the physical tracker uploads coordinates.

## Read-only tracker sharing

An owned device may be shared with a signed-in account. Both new and existing
accounts must accept the invitation using the invited email address. A pending
invitation gives no access. The API does not disclose whether the address has
registered. A viewer receives `access: "viewer"` in GET /v1/devices. The viewer
can read position, battery and full position history, including data recorded
before acceptance. The device list omits the SIM number for viewers. Commands,
SMS, diagnostics, profiles applied to devices, rename, deletion and sharing
remain owner-only. WebSocket changes notify viewers to refresh authorized data.

- GET /v1/devices/{device}/shares returns smtp availability and shares with id,
  email, status (pending, expired, active) and expires_at for invitations.
- POST /v1/devices/{device}/shares accepts email, send (boolean) and language
  (en, ru, uk or de). With send=true the server mails the invitation and omits the
  token from the 201 response. Otherwise the response includes a one-time token.
  A duplicate address or a full list (100 rows) returns 409. Remove expired or
  unwanted invitations before reissuing. Mail failure invalidates the pending
  token and returns mail_failed.
- POST /v1/invitations/accept accepts token and returns device. Tokens expire
  after seven days. The SPA consumes the #invite fragment, requires confirmation
  and posts the secret in the authenticated request body. Only its SHA-256 hash
  is stored. The atomic update removes the hash on acceptance.
- DELETE /v1/devices/{device}/shares/{id} cancels an invitation or revokes
  access. Previously viewed or copied data cannot be recalled.

### Personal places

Authenticated users list their own places with GET /v1/places. POST /v1/places
creates a place. PUT or DELETE /v1/places/{id} updates or removes it. Place fields
are name, address, latitude and longitude in decimal degrees. Device sharing
does not grant access to places. POST /v1/places/search accepts address and
returns results. POST /v1/places/reverse accepts latitude and longitude and
returns an address. Both proxy user actions to the Nominatim base URL
(NOMINATIM_URL, default https://nominatim.openstreetmap.org). The public
endpoint is for a small single-instance deployment only. Use a dedicated
provider before scaling. Search results are cached in memory.

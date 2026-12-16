# External GPS trackers

The API can receive binary TCP traffic directly. No Traccar service or database is required. All listeners default to disabled. The native HTTPS API and ESP32 settings stay unchanged.

| Protocol | First port variable | Decoded TCP messages |
| --- | --- | --- |
| `teltonika` | `TRACKER_TELTONIKA_PORT` | 15-digit IMEI login, Codec 8 and 8 Extended position batches |
| `gt06` | `TRACKER_GT06_PORT` | BCD login 01, GPS 12 and 22 with the standard GPS prefix, heartbeat 13 |
| `ruptela` | `TRACKER_RUPTELA_PORT` | Records 01 and 44 hex, including the extended IO identifier layout |

Tested with byte fixtures and local TCP sockets. Verify the exact model and firmware before relying on it. Configure UTC on GT06. Alarm variants, vendor commands, split Ruptela record reconstruction, CAN interpretation, UDP and native TLS are outside this implementation. Extra sensor fields vary by model. Teltonika maps ignition (239), movement (240), external and battery millivolts (66 and 67) and battery percentage (113) when available. Other IO values are skipped. The battery endpoint reports -1 for an unknown percentage.

## Add a tracker to your own account

1. Sign in, open **Add tracker** and choose **Third-party tracker**. Select the exact model. A disabled model means that the service has no listener configured for its protocol.
2. Check the SIM has mobile data and SMS. Use the authorized phone number. Read the 15-digit IMEI on the device or send the identification message shown by the app. Android offers direct SMS with per-message confirmation and local reply parsing. Alternatively use the system composer and enter the reply manually. On the web copy the message and send it from your phone. Check the recipient and leading spaces before sending.
3. Enter the IMEI and a name. The service creates a tracker in your account and shows its assigned host and port. The device remains unseen until data arrives. You can reopen setup from the tracker menu. Keep the assigned destination private.
4. Save the original server settings from the first replies. If mobile data already works, leave the APN untouched. Use the optional plain APN command only when needed. For a SIM requiring credentials use the vendor configurator. Changing the primary destination can interrupt an existing monitoring service.
5. Send the destination message, wait for the tracker to confirm, then send the readback message. Check the returned address, port and TCP mode. If an SMS fails, stop and check the model, authorized sender, password and firmware. Do not send passwords or entire SMS replies to the service.
6. Take the unit outdoors and use **Check for GPS data**. Check the time of the last upload against the setup time. A successful SMS reply alone cannot confirm GPS reception. If necessary restore the original settings with the vendor tool.

### Model-specific steps

For Teltonika start with `getver`. Without SMS credentials every message starts with **two spaces**. Otherwise replace those spaces on the phone with the SMS login and password, each followed by one space. The wizard reads parameters 2004, 2005 and 2006, updates just those three and reads them again. TCP is 0. Use Codec 8 or 8 Extended. See the [command list](https://wiki.teltonika-gps.com/view/FMC920_SMS/GPRS_Commands).

| Model and first-start guide | Setup check |
| --- | --- |
| [FMC920](https://wiki.teltonika-gps.com/view/FMC920_First_Start) | Check the device has power and a network connection. The [secondary duplicate server](https://wiki.teltonika-gps.com/view/FMC920_GPRS_settings) is an alternative to changing the primary server. |
| [FMC130](https://wiki.teltonika-gps.com/view/FMC130_First_Start) | Leave the installed input and ignition configuration in place. |
| [FMC125](https://wiki.teltonika-gps.com/view/FMC125_First_Start) | The server change leaves serial accessory settings untouched. |
| [FMC150](https://wiki.teltonika-gps.com/view/FMC150_First_Start) | Basic GPS reception needs no change to the CAN settings. |
| [FMC650](https://wiki.teltonika-gps.com/view/FMC650_First_Start) | The wizard reads each parameter separately per the [FMC650 command list](https://wiki.teltonika-gps.com/view/FMC650_SMS/GPRS_command_list). Use the label if the version response omits IMEI. |
| [FMC003](https://wiki.teltonika-gps.com/view/FMC003_First_Start) | Plug into the powered OBD socket and wait for network registration. |
| [FMC230](https://wiki.teltonika-gps.com/view/FMC230_First_Start) | Check external power before waiting for a reply. |
| [FMC880](https://wiki.teltonika-gps.com/view/FMC880_First_Start) | Check the battery-mounted unit is awake before configuring it. |
| [FMC234](https://wiki.teltonika-gps.com/view/FMC234_First_Start) | Use normal external power during setup. The backup battery can have a different reporting schedule. |
| [TAT240](https://wiki.teltonika-gps.com/view/TAT240_First_Start) | The modem sleeps between reports. Allow a [wake window](https://wiki.teltonika-gps.com/view/TAT240_SMS/GPRS_Commands) for each reply. |
| [FMB920](https://wiki.teltonika-gps.com/view/FMB920_First_Start) | Verify local 2G data coverage and a compatible SIM. |
| [FMB125](https://wiki.teltonika-gps.com/view/FMB125_First_Start) | Verify 2G coverage. Preserve peripheral settings. |
| [FMB120](https://wiki.teltonika-gps.com/view/FMB120_First_Start) | Verify 2G coverage. Read the existing server before switching. |
| [FMB130](https://wiki.teltonika-gps.com/view/FMB130_First_Start) | Verify 2G coverage and keep ignition settings intact. |
| [Concox GT06N](https://www.manualslib.com/manual/922101/Concox-Gt06n.html?page=9) | Check 2G service and UTC. Send [PARAM# and GPRSSET#](https://www.manualslib.com/manual/922101/Concox-Gt06n.html?page=11), then the assigned SERVER command and GPRSSET# again. |
| [Jimi IoT JM-VL03](https://manuals.plus/m/4c26307648ebbcf70ad0d2d6f2a2746cf380cf10aa154c6f3554c49dc78eb944) | Check the regional LTE variant and UTC. Use PARAM#, GPRSSET#, SERVER and GPRSSET#. Mode 1 selects DNS, 0 selects IPv4. Verify the firmware sends a supported GPS frame. |
| [Ruptela Eco5](https://doc.ruptela.com/resources/Storage/tracking-devices-publication/PDF/Device%20Center%20User%20Manual.pdf#page=27) | Request [imei](https://my.ruptela.com/en/articles/9447248-basic-troubleshooting-via-sms) with one leading space, or the SMS password followed by a space. For IPv4 use getapn, setconnection and getapn. Preserve APN and backup settings with *old* placeholders. For DNS use Device Center → Connection Settings → primary server, port and TCP. |

## Adding a model

Edit [tracker-setup.json](../src/main/resources/tracker-setup.json). Add a unique model identifier, brand, HTTPS manual URL and profile name to `models`. Use the optional `hint` for a localized setup note. Reuse an existing profile when both SMS and TCP formats match. Deploy the updated backend to refresh the catalog.

Each profile supplies a protocol, an identification query and ordered steps. Use `ipv4Steps` for an IPv4 override. Empty steps indicate vendor configuration. Preserve leading spaces required by the device. Read the old destination, optionally set APN, set the server once and verify by reading it back. The backend expands `{host}`, `{port}` and `{address_mode}`. Android fills `{apn}` locally and skips this step if blank. The web client uses the compatibility list `setup_sms`. Android uses `setup_steps`.

The native Android recipe lives in `app/src/main/assets/spurenleser-sms.json`. New reply syntax requires a parser and fixtures in Android. A new wire protocol also needs a backend decoder, listener configuration and integration tests. Test with the target firmware before rollout.

## Service configuration

GET /v1/devices/external/models returns the authenticated catalog. POST /v1/devices/external accepts only model, imei and name. The owner comes from the current session. A repeat request from the same account returns the same device. The owner receives the TCP destination and SMS bodies. Viewers receive neither. Native claim codes and BLE onboarding are independent.

Each protocol uses a separate range. Set TRACKER_TCP_HOST to the hostname or IPv4 address reachable by the tracker. Use the same port numbers end to end. TRACKER_PORT_COUNT defaults to 16 and accepts 2–256. All ports can serve many IMEIs. Example local Compose override for a private TCP gateway on the host

```yaml
services:
  api:
    environment:
      TRACKER_TCP_BIND: 0.0.0.0
      TRACKER_TCP_HOST: gps.example.org
      TRACKER_PORT_COUNT: "16"
      TRACKER_TELTONIKA_PORT: "21000"
      TRACKER_GT06_PORT: "22000"
      TRACKER_RUPTELA_PORT: "23000"
    ports:
      - "127.0.0.1:21000-21015:21000-21015/tcp"
      - "127.0.0.1:22000-22015:22000-22015/tcp"
      - "127.0.0.1:23000-23015:23000-23015/tcp"
```

**Isolation and limits.** The server routes by protocol, IMEI and destination port. Different accounts entering the same IMEI receive separate destinations and histories. Configuring the tracker determines which account gets new packets. The database retains hashed route reservations after deletion so that a tracker still transmitting cannot leak its data to another account. Each distinct account for the same protocol and IMEI consumes one slot in that range. Keep ranges stable across restarts.

The wire protocols allow IMEI spoofing. Port selection separates streams and does not authenticate a sender. A sender who knows the IMEI and guesses the port can inject false data. These listeners accept plaintext. Use a private APN or an authenticated TCP gateway and restrict connection rates. The existing HTTP reverse proxy cannot forward these frames.

## Delivery and limits

The process accepts up to 256 simultaneous tracker connections. Reads time out after 15 seconds before login and five minutes afterwards. Packet length and checksum are checked before storing records. Teltonika and Ruptela receive position acknowledgements after the MongoDB transaction commits. GT06 login and heartbeat responses echo the serial number. Standard GT06 GPS frames have no separate acknowledgement.

Canonical decoded fields and GPS time determine the event ID. The compatibility fields use a synthetic boot identifier, milliseconds for sequence and zero for unknown uptime. An identical record replayed in another batch is idempotent. Different measurements at the same time remain distinct. Invalid fixes and implausible timestamps become tracker_status events without map coordinates. Heartbeats update presence without inventing a position.

## References

[Teltonika AVL protocols](https://wiki.teltonika-gps.com/view/Codec) · [FMC920 server settings](https://wiki.teltonika-gps.com/view/FMC920_GPRS_settings) · [GT06 protocol documents](https://www.traccar.org/protocols/) · [Ruptela protocol description](https://pdfcoffee.com/ruptela-protocol-v1113-pdf-free.html)

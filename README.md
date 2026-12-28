# Heater Remote

A simple Android app that controls a Philips CX3120/01 heater without internet: room
temperature, wanted temperature, on and off, heating mode and off timer.

| Heating | Off | One-time setup | On a Polish phone |
| --- | --- | --- | --- |
| <img src="screenshots/main-heating-en.png" width="200" alt="Heating"> | <img src="screenshots/main-off-en.png" width="200" alt="Off"> | <img src="screenshots/setup-en.png" width="200" alt="One-time setup"> | <img src="screenshots/main-heating-pl.png" width="200" alt="On a Polish phone"> |

Taken on an emulator with the simulated heater.

| Path | What it is |
| --- | --- |
| `app/` | Android app source (plain Java, no libraries) and its build script |
| `HeaterRemote.apk` | The built and signed app, version 1.1 (before the hotspot setup page) |
| `SETUP.md` | One-time setup at home |
| `screenshots/` | The pictures above |
| `heater.py` | Earlier controller for a computer or Termux; `--check` tests a heater |
| `tests/simulator.py` | A simulated heater |

## How it works

- The heater speaks encrypted CoAP on UDP port 5683. `Protocol.java` has the message format,
  `Heater.java` finds the heater and keeps the connection.
- The heater joins the phone's own hotspot. It is paired once, through Philips Air+ on a second
  phone. `OwnNetwork.java` is the opt-in alternative: the app creates a WiFi Direct group with a
  fixed name and password (Android 10+).
- `MainActivity.java` is the daily screen, `SettingsActivity.java` the one-time setup.
- Texts are in `app/res/values` (English) and `app/res/values-pl` (Polish). The app follows the
  phone's language; on a Polish phone it is called Grzejnik.

Heater fields: `D03102` power, `D0310A`/`D0310C` mode (3/0 is Auto, 3/66 low, 3/67 medium, 3/65 high,
1/-127 fan only), `D0310E` target in °C, `D03110` off timer (0 none, 2 is one hour, then one more
hour per step), `D03211` minutes left on it,
`D03224` room temperature in tenths of a degree, `D0313F` heating state (65 to 67 is heating),
`D03182` a harmless field written to make the heater send its status.

## Build

    python app/build.py JDK_FOLDER ANDROID_SDK_FOLDER

Needs JDK 17 or newer, Android platform 36 and build tools 36.0.0.

The signing key is deliberately not in this repository. Without `app/heater.keystore` and
`app/heater.keystore.password` the script creates a new key, and an app signed with it cannot
be installed over the existing one. Build release versions where the original key is kept.

## Status

Tested on a real phone and heater using the phone's own hotspot, opened as the setup page
describes: the heater was paired with the Philips Air+ app on a second phone, and afterwards it
worked from this app.

Version 1.1 was also tested on an Android 16 emulator with the simulated heater, and installs and
starts on an Android 17 phone. The hotspot setup page was checked on an Android 11 emulator.

The optional alternative, where the app creates a WiFi Direct network itself, has not been tested
with a real phone or heater. It was only tried on the emulator.

`HeaterRemote.apk` does not yet contain the hotspot setup page; build it to get that.

## Credits

The protocol and field meanings come from
[philips-airctrl](https://github.com/tinkerologie/philips-airctrl) and
[ha-philips-airpurifier](https://github.com/tinkerologie/ha-philips-airpurifier) (Apache-2.0),
and [philips-heater-coap](https://github.com/mrverrall/philips-heater-coap) (MIT).

## License

MIT, see [LICENSE](LICENSE).

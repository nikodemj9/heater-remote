# Setting up Heater Remote (once, at home)

The phone needs Android 10 or newer for the simple way
(the app creates the network), or Android 8 or newer with the phone's own hotspot.

The app follows the phone's language. On a Polish phone it is called Grzejnik, and the Polish
button names are given in brackets below.

## 1. Install the app on the phone

Copy `HeaterRemote.apk` to the phone and open it. Android will ask you to allow installing
from that source, and may warn that the developer is unknown. That is expected: the app
is not from the Play Store.

## 2. Create a temporary network at home

Open the app and press **Start setup** (Zacznij konfigurację). It shows a network name
(`DIRECT-GR-Heater`) and a password. Create a WiFi network with **exactly** that name
and password, WPA2, 2.4 GHz, with internet. Any of these will do:

- a guest network on your router
- Mobile hotspot in Windows
- the hotspot of another phone

This network is needed only now.

## 3. Introduce the heater to it

Plug the heater in and **press its on/off button** to switch it on. The first time, its
WiFi light blinks orange. If it does not, for example because the heater was already paired
with your home WiFi, **hold the on/off button for 3 seconds** until it beeps and the light
blinks orange. These steps are from the
[Philips manual](https://dam.versuni.com/m/3f6d71ab767e60ef/original/CC_2024_-CX3120_UM_EU.pdf).

Then connect a phone to the temporary network and pair the heater in the Philips **Air+**
app. The heater's WiFi light should end up steady white.

## 4. Switch to the app's own network

1. Press **Save** (Zapisz) in Heater Remote.
2. Turn the temporary network off.
3. Open Heater Remote and allow the permission it asks for.
4. Unplug the heater, plug it back in, press its on/off button and wait one to two minutes.

The room temperature should appear. **This is the test that matters**: it shows that your
heater joins the phone's network and that its firmware allows local control.

## 5. Rehearse without internet

Turn on airplane mode, then turn WiFi back on, and try the app again. If it works now,
it will work in the place without internet.

## If the heater does not appear

Open **Setup** (Konfiguracja) at the bottom and look at **Connection details** (Szczegóły połączenia):

- **Own network: ON (0 joined)**: the heater has not joined. Check the name and password
  letter by letter. If they are right, turn off **This app creates the network**
  (Aplikacja sama tworzy sieć) and use the
  phone's hotspot with the same name and password, WPA2 and 2.4 GHz.
- **Own network: ON (1 joined)** but no temperature: the heater joined and does not
  answer. Its firmware may block local control.
- **Own network: FAILED**: this phone refuses to create the network. Use the hotspot.

A VPN on the phone can also block the connection. **Copy details** (Kopiuj szczegóły) copies this
information so you can send it to someone.

## Good to know

- The heater keeps the set temperature by itself. The phone can leave.
- The heater switches itself off after 16 hours without any button press.
- The app allows 10 to 28 degrees.
- Updates must be signed with the same key. Keep `app/heater.keystore` and
  `app/heater.keystore.password` private and do not lose them.
- To rebuild: `python app/build.py JDK_FOLDER ANDROID_SDK_FOLDER`

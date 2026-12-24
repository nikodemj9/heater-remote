# Setting up Heater Remote (once, at home)

The phone that will control the heater runs its own Wi-Fi hotspot, during setup and afterwards.
It needs Android 8 or newer. A second phone with the Philips **Air+** app pairs the heater.

The app follows the phone's language. On a Polish phone it is called Grzejnik, and the Polish
button names are given in brackets below.

## 1. Install the app on the phone

Copy `HeaterRemote.apk` to the phone and open it. Android will ask you to allow installing
from that source, and may warn that the developer is unknown. That is expected: the app
is not from the Play Store.

## 2. Turn on the hotspot

Open the app, press **Start setup** (Zacznij konfigurację), then **Open hotspot settings**
(Otwórz ustawienia hotspotu). Android does not let an app switch the hotspot on itself, so
switch it on there. Set:

- 2.4 GHz (on some phones this is called "extend compatibility") and WPA2
- turning off automatically: **off**, or the hotspot stops when nothing uses it
- mobile data: on, so that the heater has internet while it is paired

Note the hotspot's name and password.

## 3. Pair the heater with a second phone

Plug the heater in and **press its on/off button** to switch it on. The first time, its
WiFi light blinks orange. If it does not, for example because the heater was already paired
with your home WiFi, **hold the on/off button for 3 seconds** until it beeps and the light
blinks orange. These steps are from the
[Philips manual](https://dam.versuni.com/m/3f6d71ab767e60ef/original/CC_2024_-CX3120_UM_EU.pdf).

Then pair the heater in the **Air+** app on the second phone. When it asks for WiFi, give it the
name and password of the first phone's hotspot. The heater's WiFi light should end up steady white.

## 4. Check the app

Back on the first phone, press **Save** (Zapisz). The room temperature should appear within a
minute or two. **This is the test that matters**: it shows that your heater joins the hotspot
and that its firmware allows local control.

## 5. Rehearse without internet

Turn mobile data off, leave the hotspot on, and try the app again. If it works now,
it will work in the place without internet.

## If the heater does not appear

Check that the hotspot is on, then open **Setup** (Konfiguracja) at the bottom and look at
**Connection details** (Szczegóły połączenia). **Phone addresses** should not be empty. If the
heater is paired and still does not appear, unplug it, plug it back in and press its on/off
button. A VPN on the phone can also block the connection. **Copy details** (Kopiuj szczegóły)
copies this information so you can send it to someone.

## If the hotspot cannot be used

The app can create a network itself instead (Android 10+): turn on **The app creates the
network instead** (Zamiast tego sieć tworzy aplikacja) in Setup. That network has no internet,
so first pair the heater to another network that has internet and uses the same name and
password, then turn that other network off.

## Good to know

- The heater keeps the set temperature by itself. The phone can leave.
- The heater switches itself off after 16 hours without any button press.
- The app allows 10 to 28 degrees.
- Updates must be signed with the same key. Keep `app/heater.keystore` and
  `app/heater.keystore.password` private and do not lose them.
- To rebuild: `python app/build.py JDK_FOLDER ANDROID_SDK_FOLDER`

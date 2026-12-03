# DeX Dashboard

A simple Android app to quick-launch Samsung DeX settings.

This project is mainly made for Galaxy A series devices. Those phones have the DeX component inside
but not exposed, because only flagship and FE series officially support Samsung DeX. DeX Dashboard
surfaces the settings that are already on the device.

## Dex Touchpad

The touchpad is hidden inside One UI, so DeX Dashboard needs a helper app to switch it on. That
helper is [Shizuku](https://shizuku.rikka.app/)

1. Install Shizuku and start it. Shizuku shows you how: it uses wireless debugging in Developer
   options and takes about a minute.
2. Open Dex Touchpad in DeX Dashboard and read the short explanation. Allow the app when Shizuku
   asks.
3. Tap **Start touchpad**.

Shizuku stops when the phone restarts. Start it again, then tap **Start touchpad** once more.

The touchpad is experimental. If your firmware does not expose it, the app says so instead of
pretending it worked.

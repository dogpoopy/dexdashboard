## The problem

The touchpad screen is
`com.android.systemui/com.android.systemui.dextouchpad.activity.TouchpadActivity`. It is not
exported, so a normal app cannot start it, and `am start` as the shell user is refused too: the
activity lives inside One UI's own system UI package, and only the system may open it.

## The way in

The system can be asked to open its own screens through the assist gesture. The app:

1. sets the phone's assistant to the touchpad screen
   (`settings put secure assistant com.android.systemui/…TouchpadActivity`),
2. calls the hidden `SearchManager.launchAssist(Bundle)` through reflection, which the system runs
   as itself and which therefore may open the hidden screen,
3. waits about a second, then checks `dumpsys activity activities` for a resumed touchpad, trying
   once more before giving up,
4. puts the assistant the phone had back, and checks that the phone took it.

Every step runs as the shell user through [Shizuku](https://shizuku.rikka.app/), so the app itself
holds no special permission.


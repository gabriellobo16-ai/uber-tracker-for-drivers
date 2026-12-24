# Uber Tracker for Drivers

Independent driver-assist tool. Not affiliated with, endorsed by, or sponsored by Uber.

## Cloud builds and updates

1. Create an empty **public** GitHub repo. The app reads releases without logging in, so a private repo won't work.
2. Run `SETUP_SIGNING.bat`. It makes your update key and copies it to the clipboard.
3. In the repo: Settings > Secrets and variables > Actions > New repository secret. Name it `UPDATE_KEY_BASE64` and paste.
4. Push this folder to the `main` branch. The build shows under the Actions tab, then a release appears.
5. On the phone, open the repo's Releases page and install the APK once.

After that, every push to `main` makes a new release. In the app, tap **Check for Updates**, then **Update Now**.

Back up `signing/update-key.p12`. If it is lost, the app has to be uninstalled and installed again, which erases its data.

## Build on your own computer

Double-click `BUILD_APK.bat`, or open this folder in Android Studio and press Run. If it fails, see `build-log.txt`.
Android won't install a local build over a newer cloud build. Raise `appVersionCode` in `gradle.properties` to do that.

Toolchain: Android Gradle Plugin 9.2.1 with its built-in Kotlin, Gradle 9.4.1, KSP 2.3.4, Java 17.

## Test on a phone first

1. Install the debug APK, tap **I'm Online**, and allow the floating strip.
2. Hold the app icon and choose **Calibrate offer area**. Load a screenshot of a real offer, fit the box, and tap **Test read**.
   Offer cards vary by city and change over time. If a number is missed, add the card's text as a new case
   in `OfferParserTest` and adjust `OfferParser`.
3. If the strip says "This screen can't be read", the driver app is blocking capture. The manual calculator still works.

Android stops screen capture when the phone locks. Tap the re-arm banner afterwards.

## Google Play

This version updates itself, which Google Play does not allow. To publish there, remove `AppUpdater`, its button, and the
`REQUEST_INSTALL_PACKAGES` permission, set `targetSdk` to 36, and choose a name without the Uber trademark.

Uber has said that third-party tools that bypass its system break its terms. Read the current terms first.

## How it works

| Folder | What it holds |
|---|---|
| `engine/` | Offer parsing, demand, zones, trap rides, coaching. Plain Kotlin with no Android code, covered by unit tests. |
| `data/` | Room database, encrypted settings, CSV and zone-pack files. |
| `service/` | Online session, screen reading, floating HUD, app detection. |
| `update/` | Updates from GitHub Releases. |
| `ui/` | Main screen and calibration. |

- Statistics stay `UNKNOWN` or `LEARNING ZONES` until there are enough of the driver's own offers:
  8 offers and 5 waits for a zone, 5 waits for a drop-off tag, about 5 online hours for a general demand baseline.
- An address on a card has no coordinates, and looking one up needs the internet. The app learns where an area is
  from nearby pickups, Until then `TOWARD HOME` and return miles stay unknown.
- Zones are learned in the background and have no screen of their own. `ZonePackCodec` is kept but nothing in the app calls it.
- **Ride History** draws each shift from positions recorded while online. Pickups and drop-offs are estimated from where
  the car stopped, using the time and distance on the card. There are no street names, because map tiles need the internet.
- **Red or green** depends only on net $/hr against the driver's hourly goal. Low $/mi, slow drop-offs and direction are notes.
- **Rides are tracked automatically.** `TripTracker` recognizes the driver app's own wording ("Waiting for rider", "Start UberX",
  "Dropping off", "Complete UberX"). The fare is added when the ride is completed. If Uber changes its wording, update the
  patterns in `RideScreen`. **Done** on the HUD finishes a ride by hand.

## Choices that differ from the original spec

- The service also declares the `location` and `specialUse` types. Android 14 will not start a `mediaProjection`
  service without capture consent, so the goal strip needs a type of its own when capture is declined or stops.
- The app uses the internet only for **Check for Updates**. The telemetry uploader that ML Kit adds is removed.
- Every feature is free. There is no purchase or billing code.

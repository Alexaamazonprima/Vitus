# Sphere 360

An Android app that shoots a full 360° × 180° photo sphere with the main camera and stitches it **on the phone**. It's tuned for the Xiaomi 15 (Snapdragon 8 Elite, Light Fusion 900 main camera) and works on any Android 10+ phone that has a gyroscope.

## Get the APK

**Option A: GitHub Actions (no Android Studio needed)**
1. Create a new **private** repository on GitHub and upload the contents of this folder (keep the `.github` folder).
2. Open the **Actions** tab. The "Build APK" workflow starts by itself (or click *Run workflow*).
3. After about 5–8 minutes, download the `Sphere360-apk` artifact, unzip it and install the `.apk` on the phone.
   On Xiaomi you'll need to allow "Install unknown apps" for your file manager or browser.

The runner's debug signing key is cached between builds, so new builds install over the old one. If you want a key that never changes, add these repository secrets:
`KEYSTORE_BASE64` (your `.jks`, base64-encoded), `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`.

**Option B: Android Studio**
Open the folder, let Gradle sync, then use *Build → Build App Bundle(s)/APK(s) → Build APK(s)*.
You can also run `./gradlew assembleRelease` (needs JDK 17 and the Android SDK).

## First start
- The app asks for Camera and Notifications, and requires "Battery: unrestricted".
- On Xiaomi/HyperOS it also opens **Autostart** and **Battery saver → No restrictions**. HyperOS doesn't let apps read those two settings, so you confirm them with a checkbox.
- A short tutorial appears the first time you shoot.

## How to get the cleanest sphere
1. **Turn the phone around its lens, not around your body.** Keep your feet still and move the phone in a small circle around the camera. Almost all ghosting and "smearing" in phone panoramas comes from parallax: the camera moves sideways when you rotate around your body, and the stitcher can't undo that. A tripod with a panorama head gives perfect results.
2. Aim the white circle at the orange dot and hold still. The shot fires automatically, but only when the gyroscope says the phone is steady (below about 3.4°/s). At 1/100 s that keeps motion blur under about 2 px.
3. Avoid people or cars moving through the overlap areas.

## What happens under the hood

**Capture**
- Main camera chosen from Camera2 metadata (the lens closest to 24 mm equivalent; on the Xiaomi 15 that's the 23 mm Light Fusion 900). The full 4:3 sensor area is used at zoom 1.0. The default output is the 4-in-1 binned 12.5 MP image (2.4 µm pixels, cleanest). "Largest" in Settings uses whatever bigger size the camera offers to third-party apps.
- The shot grid is planned from the *real* lens FOV, then checked by sampling the whole sphere until every direction is covered with the requested overlap.
  - Xiaomi 15 at 30 % overlap: **vertical 29 photos** (3 rings × 9 + zenith + nadir), **horizontal 23 photos** (3 rings × 7 + 2).
- Exposure is metered once, then locked for every frame, together with white balance and focus, so all frames match. The rule is: the longest allowed shutter time (default **1/100 s**, which is also flicker-free under 50 Hz lighting) and therefore the **lowest possible ISO**. If even base ISO is too bright, the shutter gets faster. Manual ISO/shutter is available in Settings.
- Noise reduction, edge enhancement and aberration correction are set to high quality, the HAL's distortion correction is used when available, and OIS is on.
- Sensors:
  - `GAME_ROTATION_VECTOR` (gyroscope + accelerometer fused in the sensor hub, levelled by gravity, not disturbed by metal indoors) is the attitude source.
  - The gyroscope gates the shutter.
  - Linear acceleration detects sideways movement.
  - The magnetometer's rotation vector stores the compass heading.
  - Everything is sampled at the hub's maximum rate. Each frame gets the attitude interpolated at the exact middle of its exposure, using camera timestamps on the same clock as the sensors.

**Stitching** (all on the phone, in a foreground service, so you can leave the app)
1. SIFT features on every frame, run in parallel.
2. Sensor-guided matching: only keypoints that the gyroscope predicts to be in the other frame are compared. A match must land within 6° of its prediction, and a 2-point rotation RANSAC then keeps only the geometrically exact matches.
3. Bundle adjustment of all camera rotations, plus the focal length and the radial lens distortion (Levenberg–Marquardt with a Huber loss). Every rotation is softly tied to its sensor attitude, so frames of plain sky or white walls stay where the sensors put them and the horizon stays level.
4. Exposure (gain) compensation per frame and per colour channel.
5. Seams: every output pixel comes from the frame whose centre is closest, which is the least-distorted and sharpest part of each photo.
6. Multi-band (Laplacian pyramid) blending with real 360° wrap-around, so there is no seam at ±180°.
7. Any uncovered pixel is filled by push-pull interpolation, so there are no black holes. The JPEG is written with 4:4:4 chroma, Google Photo Sphere XMP and EXIF.

Output: 8192 × 4096 by default (6144 or 12288 in Settings; 12288 is offered on phones with 12 GB of RAM or more). It takes roughly 1–3 minutes on a Snapdragon 8 Elite.

**Viewer**: an OpenGL ES 3 shader turns every screen pixel into a viewing ray, so there's no sphere mesh and no pinching at the poles. Drag to look around (with inertia), pinch to zoom, double-tap to zoom.

## Saving and sharing (⋮ menu in the viewer)
- **Save to device gallery**: copies the photo into MediaStore (`DCIM/Sphere360` by default; you can change this in Settings).
- **Upload to Google Photos**: opens Google Photos' "Upload to Photos" screen. Google offers no silent-upload API for third-party apps unless you set up your own Google Cloud OAuth project, so the upload needs one tap in Photos.
  - The automatic setting saves to your gallery folder, which Google Photos backs up if backup is on for that folder (`DCIM/Camera` is backed up by default).
  - It also adds an "Upload to Google Photos" button to the finished notification.
- **Send / share**: the normal Android share sheet.

Every copy carries the Photo Sphere XMP (`ProjectionType=equirectangular`, `UsePanoramaViewer=True`, …), so Google Photos and other 360° viewers open it as a sphere. Whether Xiaomi's own Gallery app shows it as a sphere or as a flat 2:1 image depends on the HyperOS version.

## Easter eggs
The app includes Evangelion, Bakemonogatari and Scum's Wish references, as short attributed quotes and parodies:
- 32 rotating lines on the stitching screen
- a home-screen greeting
- capture hints, including undo ("Shitsurei, kamimashita") and spinning too fast ("Anta baka?!")
- tutorial footnotes
- the discard and delete dialogs, which use a Hanabi-style line ("Nothing is more disgusting than being loved by a photo you don't love.")
- the "ready" pop-up and notification
- the permissions screen
- the Settings footer

They're text only: the stitcher, the photo and its metadata are never touched. You can turn them off in Settings → Fun → Anime easter eggs.

## Honest limits
- Nobody can promise 100 % perfect stitching from a hand-held phone. Parallax from hand movement and objects that move between shots can still leave small ghosts. The pipeline keeps them as small as the geometry allows, and multi-band blending hides exposure seams.
- If you skip the nadir shot, the spot under your feet is filled in smoothly (it will look blurred).
- The 50 MP mode only works if Xiaomi exposes 50 MP to third-party apps on your firmware. Otherwise the app uses 12.5 MP.

## Verification done before shipping
The stitching math was checked against synthetic captures rendered from a known scene. The test frames had 0.6° sensor noise, gyro drift, a 3 % wrong focal length, lens distortion, a ±7 % exposure spread and JPEG compression.
- Bundle adjustment brought the alignment error from 20.9 px down to 0.86 px, and recovered the focal length (677.0 vs 677.2) and the distortion (−0.0199 vs −0.020).
- The result had full coverage, no seam at ±180°, and 31 dB PSNR against ground truth, in both portrait and landscape.
- The Kotlin core (math, planner, bundle adjuster, CamModel) was compiled and run on the JVM. The stitcher compiled against signature stubs.
- The Android/Compose layer could not be compiled in that environment, so the first CI build is its compile check.

## Project layout
```
app/src/main/java/dev/sphere360/app/
  capture/   OrientationTracker, CapturePlanner, CameraController (Camera2), CaptureEngine
  stitch/    Registration (SIFT + RANSAC), BundleAdjuster, Pyramids, Stitcher, JpegMeta (XMP/EXIF)
  processing/ ProcessingService (foreground, notifications), ProcessingBus
  viewer/    PanoramaView (GLES3)
  export/    Exporter (MediaStore, Google Photos, share)
  ui/        Compose screens (home, capture, processing, gallery, viewer, settings, permissions)
```

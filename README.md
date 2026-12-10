# Shotfinder

An Android camera that finds the shot while you're taking it.

- **Scan**: on-device AI finds your subject (people, pets, objects, or the brightest light),
  the horizon and the exposure, then draws the best frame in yellow.
- **Draw your own frame**: drag on the screen; it locks when you let go.
- **Live guidance**: the frame sticks to the scene as you move. Follow "Aim left / up",
  "Rotate to level", then "Centred · tap to zoom", and shoot.
- **Scene types**: recognises Portrait, Pet, Food, Landscape, Sunset, Night or Everyday and changes
  its framing rules, tips and edit to suit. Tap the scene label to pick one yourself.
- **Night mode**: on phones that allow it (e.g. Pixel 8a/9a), Night scenes are shot with the phone's own
  Night mode, then the app switches straight back to live coaching. The bottom line shows which modes your phone allows.
- **Pro mode**: manual shutter speed and ISO, with a Night preset and tips.
- **Auto shoot**: scans, lines up, zooms and takes the photo by itself when you're steady and level.
- **Pro edit**: automatic exposure, white balance, highlights/shadows, clarity, sharpening, colour and
  horizon straightening, tuned per scene. Fine-tune with one slider (Light, Contrast, Highlights,
  Shadows, Warmth, Colour, Clarity, Straighten), then add a film look (Warm 400, Night 1600, Faded,
  Mono, Vivid) and a frame (Gallery, Instant, Date stamp). Saved to Photos › Shotfinder.

Everything runs on the phone. No account, no internet needed after install.

## Get the APK
Open **Releases → latest → Shotfinder.apk** on your Android phone, then allow "Install unknown apps"
for your browser when asked.

## Build it yourself
GitHub Actions builds it on every push to `main` (see `.github/workflows/build.yml`).
Locally: download the model into `app/src/main/assets/efficientdet_lite0.tflite`
(URL in the workflow), then `gradle assembleRelease` with Android SDK 34 and JDK 17.

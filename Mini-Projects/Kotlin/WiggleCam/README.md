# WiggleCam

An Android camera app that makes **wiggle stereoscopy** animations. These are the "wigglegrams"
where the subject stays frozen and the scene swings around it. It was written for multi-lens phones
such as the Galaxy S26 Ultra but runs on any Android 10+ phone.

## Capture modes

| Mode | How it works | Best for |
|---|---|---|
| **Lens sync** | Fires the selected lenses at the same instant. It first tries the logical multi-camera (one capture request; 7 resolutions; full set, then 3-lens and 2-lens subsets; preview on the logical or a physical lens). If the phone refuses, it opens each lens as a separate camera, streams them all and picks the frames whose sensor timestamps are closest. The achieved time spread is shown after capture. | People, pets, water: anything that moves |
| **Lens sequence** | Opens each lens in turn and grabs a frame from each. Used automatically when the phone refuses to stream the lenses together. | Still subjects |
| **Sweep** | Records ~1.8 s from the main camera while you slide the phone sideways, then keeps 3–9 evenly spaced frames. AE/AWB are locked during the sweep. | The strongest 3-D effect. Works on any phone |

After capture you **tap the subject**. The app then:

1. Uses focal length and sensor size to bring every lens to a common scale (so 1x and 3x frames can be compared).
2. Finds the subject in every frame with a coarse-to-fine normalised cross-correlation search. The search checks several scales and refines to sub-pixel accuracy.
3. Crops every frame so the subject lands on the same pixel. Uses the largest window all frames can fill.
4. Matches colour and brightness between lenses and orders the frames by viewpoint.
5. Plays them as a ping-pong loop.

## Export

* **Motion Photo** (`WIGGLE_*.MP.jpg`): a JPEG of the frozen frame with the wiggle MP4 embedded
  (Google Motion Photo v1 XMP container). Google Photos plays it as a motion photo. Samsung Gallery
  may show only the still, depending on One UI version.
* **MP4** (H.264, ~6 s loop) → `Movies/WiggleCam`
* **GIF** (720 px, infinite loop) → `Pictures/WiggleCam`

## Getting good results on an S-series Ultra

* **Hold the phone in landscape.** The rear lenses sit in a vertical column, so in landscape they are side by side and the wiggle is horizontal. The shutter stays disabled until the phone is horizontal.
* **Get close.** The lenses are only ~1–2 cm apart, so parallax is small. Subjects 30–80 cm away with a distant background wiggle best.
* **1x + 3x** is usually the best lens pair. Ultrawide or 5x frames must be cropped and scaled a lot to match, which costs resolution.
* Want a bigger, more dramatic wiggle? Use **Sweep** and slide 5–15 cm.

## Phone support caveat

Third-party access to physical lenses is up to the phone maker. Samsung has historically exposed some lenses and hidden others.
Tap **Lens info** in the app to see what your phone exposes: logical groups, physical ids, focal lengths, lens poses,
and whether ids hidden from the camera list still answer. If simultaneous streaming is refused, the app tries smaller
resolutions, then falls back to *Lens sequence*. If no lenses are exposed at all, *Sweep* still works.

## Build

```
cd Mini-Projects/Kotlin/WiggleCam
./gradlew assembleRelease      # needs the Android SDK (compileSdk 36)
```

Every push that touches this folder also runs the `WiggleCam APK` GitHub Actions workflow. Download the APK from the
run's **Artifacts** section and sideload it (allow "Install unknown apps"). The release build is signed with the
debug key, so it is for personal use only.

No androidx dependencies: the app uses only the plain Android framework plus kotlinx-coroutines.

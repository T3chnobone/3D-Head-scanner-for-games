# Head Scanner (Android, ARCore Depth)

Version **0.65**. The version is shown in the bottom-right corner of the app and set by `versionName` in `app/build.gradle.kts`.

Captures a person's head and neck with the phone's rear camera and exports a textured
low-poly 3D model:

| Output | Value |
|---|---|
| Geometry | Low: 1500 triangles, High: 3500 triangles (chosen on the start screen) |
| Texture | 1024 × 1024 PNG |
| Style | Realistic (smooth) or GoldenEye: Source style (Half-Life 2 mod character look: smooth head, crisp graded photo face with baked soft lighting and shadows in the creases) |
| Format | `<name>.obj` + `<name>.mtl` + `<name>_texture.png` |
| Location | `Downloads/HeadScans/<name>/` (Share button also offered) |

After processing, a 3D preview appears (drag to spin, pinch to zoom; **Reset view** zooms back out). The model is saved at its real measured size. The lighting is taken out of the photo on the face: the app works out how brightness follows the surface direction (a light from one side, and its colour), divides it out, evens out leftover shadows and tones down shiny highlights, so the texture is flat, even skin colour ready for a game engine to light. In Selfie mode the **head is measured from your photos**: an on-device person cut-out (ML Kit Selfie Segmentation) finds your outline in each photo, and the generic skull's width, height, depth and position are fitted so it matches your outline from every angle, with your scanned face set into it. A few millimetres are allowed for hair. The preview shows the measured size (e.g. *Head 15.4 × 21.0 × 19.6 cm*); if your outline can't be found (busy background, poor light) it falls back to average proportions and says so. Turn your head well round each way while capturing, as the side-on views give the depth. You can change the **hairstyle** and pick a **Post process** right on the preview: None, GoldenEye: Source style, **AI sharpen** (Real-ESRGAN redraws the face texture sharply), **AI denoise** (Real-ESRGAN's denoise model takes out camera grain) or **AI skin detection** (a MediaPipe segmenter tells skin from hair, eyebrows and clothes in every photo, so the skin colour, lighting fix and hair colour are measured from clean skin). The AI models run on the phone, offline. **Match head skin to face** (under the Post process list) shifts the painted skin on the rest of the head onto the finished face colour; tap it again to undo. A **Beard** list under the hairstyle paints facial hair (None, Stubble, Short beard or Full beard) in the colour of the facial hair in your photo; it is painted on the texture, the head shape doesn't change. Each hair is a single fine dark dot, densest along the jaw and chin, thinning up the cheeks and fading softly onto the neck, with a faint shadow under it, so it reads as real stubble rather than blocks. The beard is placed from your own face points (mouth corners, lips, nose, chin, jaw and the face edge by the ear), so it follows your mouth and jaw and stays off the lips. The ears keep their own skin (debug tick box **8**, on by default): what counts as ear comes from the outline of the fitted head model's own outer ear, so it stops where the ear meets the head and doesn't spill onto the cheek in front; no head skin pattern (only a faint grain), beard or face colour on them, a little redder, with shading worked out from the ear's own shape: a lighter rim, and darker, warmer inner folds and bowl. The ear's overall colour is then matched to the head skin right around each ear (only a touch redder), so the ears keep their own skin but don't look a different colour from the head. The **⋮** menu has a **Fix photo** section with **Continue facial hair onto the head**: it measures how much stubble or beard the photo shows at the edge of the face and carries it on over the painted cheeks, jaw and under the chin, so it doesn't stop at the face edge. It also has a **Debug: head texture** section with four switches (all off when the app starts); changing them while a head is previewed rebuilds it: **1. Photos over the whole head** (the photos are used wherever they saw skin, not just on the face; the AI segmenter keeps out background and clothes), **2. Real hair from the photo** (where the segmenter sees hair), **3. Real skin where no photo reached** (a large patch of real cheek skin, repeated without seams, instead of flat colour) and **4. Wider blend + match head skin** (about 10 cm fade from the face edge, head skin always matched to the face) and **5. Mirror weak side of face** (on by default: a side of the face only seen at an angle takes the better side's skin, faded in over about 1.5 cm and colour-matched to the skin around it), **6. Real skin in random pieces** (the real skin is laid as many small, randomly placed and turned pieces that blend into each other, so no pattern repeats) and **7. Natural skin colour variation** (soft blotches, redder ears, a slightly paler scalp with faint dots, a slightly darker neck). Three shine fixes are on by default: **9. Remove shine using the other photos** (shine moves when the camera moves but skin colour doesn't, so for each spot a photo much brighter than the other good photos of it is dropped), **10. Stronger lighting removal** (the lighting on the face is fitted with the full 9-term spherical-harmonics model on the real 3D face shape and divided out) and **11. Give shiny spots the skin colour back** (shine left over that only one photo saw is pulled down to the surrounding skin and given its colour back). **12. Even out colour between photos** (on by default) gives each photo one brightness and colour correction, solved so that where two photos see the same spot they agree, so the face isn't a patchwork of slightly different photos. The face has its own texture islands at about 3.5× the texel density of the scalp, back and neck, so it is much sharper in the 1024 px texture. The sharp still photo taken at Finish is retaken (up to 3 times) if it doesn't line up; if it still doesn't, you get advice and can **Try again**, **Continue without it** or **Cancel** back to the start. The preview says whether the sharp photo was used. In Selfie mode, the tracking camera only gives small photos (often 640×480), so the app also takes **sharp photos of the sides of the face** during the scan: when you're turned about half way to one side, tracking pauses for about a second while the normal camera takes a full-resolution still, which is lined up with the view just tracked (hold still when it says so). If one doesn't line up, it tries again the next time you turn that way. All three sharp photos (front, one side, the other side) texture the face and the sides of the head, and their outlines are used with the others to measure the head; the preview lists which ones lined up. **1. Photos over the whole head** is now on by default (except on the ears, which keep their own skin). The GoldenEye: Source style no longer leaves a dark line along every texture seam (its sharpening read stale padding past the island edges). After you discard a head, a tip explains cross-polarised light (a polariser sheet on the light and a polariser filter on the lens at about 90°), which stops shine at capture time; it has a *Don't show again* button. The **—** and **⋮** (settings) buttons sit just under the instructions. **—** minimises the instructions to one line and folds the match button away (tap **+** to bring them back). The head rebuilds around your face by itself a moment after you let go of a slider, with no Apply button. Tap **Save** to name and save it, or **Discard**. The Save dialog has a **Save as** list (it remembers your last choice): **OBJ + PNG**, **glTF .glb** (model and texture in one file, for Unity, Unreal, Godot and Blender), **Half-Life 2 / Source** (an SMD model, an idle SMD, a QC file ready for studiomdl, and a `materials/models/headscans/<name>/` folder with the VMT and an uncompressed VTF, plus a TGA; scaled to Source units, 1 unit = 1 inch, Z up, facing +X; see `README_Source.txt` in the saved folder) or **All of the above**. The generic head has ears, and in Selfie mode the head is bent to meet the edge of the scanned face all the way round (forehead, temples, cheeks), with a soft 2 cm join, so the face never sits in front of the head like a mask. The head is kept in proportion to the face (at most about 2 cm wider each side), and the skin colour at the edge of your face is carried out over the sides of the head, so there is no colour line where the face ends.

In Selfie mode you can also pick a hairstyle for the generic head: **No hair**, **Side parting** (combed over from a side part, visible parting line), **Buzz cut** (speckled stubble), **Mohican** (a strip of tall spikes with stubble on the shaved sides), **Curtains** (centre parting, strands framing the face, jaw length, covers the ears) or **Spiky** (sharp spikes all over the top). Hair is painted with fine strands and goes through the same texture recipe as the face (sharpened, slightly desaturated, low-poly shading). Two sliders at the side of the preview change the hair **colour** (the photo colour, then natural shades from black through browns, auburn, ginger and blondes to grey and white, then the rainbow) and **tone** (dark to light), live. Hair is grown out of the scalp as part of the one mesh, so the triangle limit (1500 / 3500) always includes it. The head and neck skin tone is measured from your cheeks and forehead, and the hair colour from just above your forehead.

**3 guided photos** (v0.65): a new capture method, "Front (3 guided photos)", works like the 5-photo mode but takes only the front, your left and your right, with the same oval, pose drawing, meter and voice. It's quicker; the underside of the chin and the top of the head come from the head model instead of photos.

**Guided ARCore capture** (v0.64): the front (selfie) ARCore mode now talks you through the same five poses as the 5-photo mode (look straight, turn left, turn right, chin up, head down), with the same oval, pose drawing, turn/tilt meter and spoken steps. Each step ticks off once the head has been held there for a moment and a view from there has been captured; views are still taken all the way through. The rear mode's ring is now drawn as a map seen from above, facing the head, so the dot moves the way you walk and the arrow points the right way for the rear camera. Above the ring it says "Walk right →" or "← Walk left", and the instructions (which way to walk, too close / too far, raise the phone over the head) are spoken.

**Generic skin on rear scans** (v0.63): plain rear-camera depth scans (when no face was found to fit the head model) now get a generic skin layer too: the skin tone measured from the cheeks, with pore detail cut from there and a slightly darker neck. The Erase brush blends back to it, so erasing a rear scan shows skin instead of a see-through hole.

**Eraser skips ears and nostrils** (v0.62): the Erase brush leaves the ears and the nostrils / underside of the nose as they are, even when a stroke goes over them.

**Erase to skin, no hair by default** (v0.61): the Erase brush on the head preview now blends the photo back to the generic head underneath (the painted skin with its pore detail, and painted hair where there is hair), so rubbing out part of the face leaves plain skin instead of a hole. Hair now starts on "No hair"; "Your hair (from photos)" is still in the list.

**Texture review and erase** (v0.60): after a capture, the texture (UV map) that will be wrapped on the head is shown full screen first, with pinch to zoom. Save goes on to the 3D head; Discard starts again. On the head preview, Erase hides everything but the head: one finger rubs parts of the texture out (makes them see-through), two fingers turn and zoom. Sliders set the brush size and strength, Undo takes back the last stroke, and Save or Discard keeps or drops the changes. Erasing is kept in 3D, so it stays in place when the head rebuilds. Saved files keep the see-through parts: the PNG alpha (map_d in the .mtl), alphaMode BLEND in the .glb, and a 32-bit VTF/TGA with $translucent for Source.

**Nostrils** (v0.59): the underside of the nose is built like the ears, with its own skin. Both nostrils are placed from the face points round each opening, and shallow nostril pockets are carved into the head. Front photos see the underside edge-on, so they stretched it and left highlight and red patches there. Where no photo saw it well, it now takes the nose's own skin colour, a little shaded, with dark nostril openings and slightly redder rims. A photo that really saw it (the chin-up guided photo) is kept.

**Hair** (v0.57) is your own, built from the photos instead of picked from preset styles: the on-device hair segmenter (MediaPipe selfie multiclass) finds your hair in every photo. Where it grows on your head comes from which parts of the scalp the photos show as hair, and how far it stands out comes from your outline in each photo, where the hair meets the background. Parts no photo saw (the back of the head with one front photo) are filled in from the parts that were seen at the same height. The hair is then textured from the photos where they show it, with painted strands in your hair colour elsewhere. The Hair menu offers *Your hair (from photos)* or *No hair*. Without the segmenter, short neat hair over the usual hairline is used instead. Long hair hanging below the jaw isn't built yet.

**Hairstyles** (v0.52) are painted with clumped strand textures: fine streaks grouped into locks with darker gaps between them, darker roots and lighter tips, a soft sheen band across the hair, and a faint shadow on the skin just below the hairline. The buzz cut is fine, dense stubble that thins out at the hairline. Spiky and Mohican spikes are thinner, sharper and lean together in clumps, and the side parting and curtains follow the combed direction with a clear parting. Hair is kept off the ears using the fitted head model's real ear shape (v0.53), and spikes don't grow over the ears. Short styles (buzz cut, side parting, spiky) come down as sideburns in front of the ears, and a beard runs up to meet them in the hair's colour (v0.54). Beards use the same fine grain as the buzz cut (v0.55) rather than one square pixel per hair, and the sideburn fades out exactly as the beard fades in. Since v0.56 the beard is placed on the fitted head model rather than the old built-in head: its back edge sits just in front of the model's ear and follows the back of the jaw down from the ear lobe, its lower edge follows the jaw from the chin to the jaw angle and up to the lobe (and only runs down the neck under the chin and jaw), and its top edge by the ear is the sideburn's own edge. Where they overlap, the beard tops the sideburn up to full strength in the hair's colour instead of adding a second layer. The skin detail painted on the head is taken from the plainest patch of your cheek and keeps only fine pores, so creases no longer repeat over the scalp. A head built from one front photo (Image mode) doesn't use that photo on the neck or under the jaw.

**Capture method** is picked from the *Select capture method:* drop-down on the start screen: **Front (selfie)**, **Rear (ARCore)**, **Image** or **Front (5 guided photos)**. *5 guided photos* takes five full-resolution photos with the front camera (no AR tracking): front, turned to your left, turned to your right, chin up and head down. A voice talks you through each pose, an oval shows where your face goes, a diagram shows the pose and a meter shows how far you're turned against the target; each photo is taken by itself once you've held the pose for a moment. If a photo can't be used, the app says why, on screen and out loud (v0.58): your face couldn't be found, it's too dark or too bright, it's too small (too far away), part of it was hidden or out of the picture, more than one face is in view, or your head moved out of the pose as the photo was taken (and which way to move back). Then it takes it again. The front photo sets the face shape, the others are placed by fitting their face points to it, and all five texture the face and head in a 2048 px texture. *Image* builds a head from one picture in your library: ML Kit's on-device face mesh finds the face, the picture becomes the texture, and the rest of the head comes from the head-shape model. Use a clear, well-lit photo of one face looking at the camera.

**Head-shape model (0.28).** In Selfie and Image modes the head is no longer a generic skull: the app fits a statistical head model (the ICT Face Model from USC ICT, MIT licence, built from real light-stage head scans) to your face. Its shape controls are adjusted until its face lies on your scanned face, so the skull, jaw, ears and neck it predicts are in proportion to your face. When your outline was measured from the photos, the model's width, top and back are matched to it too. The model data is `app/src/main/assets/ict_head.bin` (made by `tools/build_ict_asset.py`); its licence is in `app/src/main/assets/ICT_FaceKit_LICENSE.txt`. FLAME isn't used because its licence doesn't allow shipping it in an app.

**Rear camera fix (0.45).** The depth maps were read with the wrong camera size on phones where the depth image and the camera texture have different shapes, which stretched every depth map and turned the scan into a jagged mess. The depth image now uses the matching camera size. Face points are matched to depth along the camera ray, the face is looked for at all four turns of each photo, and a turned view is used when no straight-on one is found. If the face still isn't found, the preview says why.

**Rear camera (0.32).** The rear scan now finds the face in the scan photos (ML Kit face mesh, lifted into 3D with the depth camera), fits the same head-shape model to the face, and measures the skull's width, top and back from the depth readings around the head. Anything below the neck (clothes, shoulders) and the background are left out, the photos only texture the face, and the rest of the head gets matched skin and the chosen hairstyle. If no face is found in the photos, it falls back to the plain depth scan and says so.

Everything runs on the phone. No server, no account.

## Requirements

* An Android phone that supports the **ARCore Depth API** (most mid/high-end phones since ~2020;
  see Google's list at https://developers.google.com/ar/devices, look for "Supports Depth API").
* Google Play Services for AR (the app prompts to install it).
* Android 7.0+.

## Texture and shape (0.19)

* **Layout:** the texture is a game-style unwrap of a few large islands (with the face in one piece and given
  about twice the resolution) instead of one cell per triangle, so it is continuous, sharper and has few seams.
* **GoldenEye: Source style:** high-pass sharpening (fine unsharp mask plus a wider high-pass that brings out
  pores and stubble), slight desaturation, and low-poly shading: big planes (forehead, cheeks, nose bridge, skull)
  are flat-shaded while the eyes, lips and ears stay smooth (OBJ smoothing groups).
* **Skin (Selfie mode):** uneven lighting on the photo face is evened out, a badly seen side of the face is
  filled in from the mirror-image side, and the painted skin on the sides, back and neck gets real pore/stubble
  detail cut from your cheek instead of a flat colour.
* **Head shape (Selfie mode):** the generic head now has a rounded back of the skull, slightly narrower temples,
  a jawline from the chin to below the ears, cheekbones, ears and a neck, all sized from your face.
* Nearest / linear filtering and DXT (BC1) compression are chosen in the game engine when the PNG is imported.

## Settings

Tap the **⋮** button (top right) for settings, which apply to the next scan:

* **Head style:** Realistic or GoldenEye: Source.

## Two scan modes

| Mode | Camera | Who holds the phone | Result |
|---|---|---|---|
| **Full head** | rear, ARCore Depth API | a friend walks around you | your real head, hair and neck shape |
| **Selfie** | front, ARCore Augmented Faces | you | your real face merged onto a generic head + neck |

Selfie mode can't see the back of your head, so the scalp and back are coloured from the hair seen above
your forehead, and the rest from your average skin tone. It also saves `alignment_check.jpg`, a photo with the
face mesh drawn on it in green, which shows whether the texture lined up.

## How to scan (full head)

The rear camera is used (ARCore depth does not work on the selfie camera), so **someone else holds the phone**
while the person being scanned sits still.

1. Sit the subject on a stool in good, even light. Hair tied back helps. Stay still for ~1 minute.
2. Point the phone at the person's head from about half a metre away and tap **Start**. No aiming is needed: the
   app finds the nearest head in view and waits for the depth sensor if it isn't ready yet.
3. Walk slowly around the head. The phone buzzes for each captured view, a white dot shows where you are on the ring
   and a yellow arrow points the way to the nearest gap. Anything from 20 cm to 1.3 m away works, and the head doesn't
   have to stay exactly centred.
4. Three-quarters of the ring is enough: the rest of the head is filled in from the sides you captured. Going all the
   way round, and raising the phone over the top of the head, is optional and gives a better result.
5. Finish standing in front of the face and tap **Finish**, then hold still for a second while a
   full-resolution photo is taken. Processing takes roughly 10–40 seconds. The files are saved to `Downloads/HeadScans/...`.

## How to scan (selfie)

1. Choose **Selfie** on the start screen, hold the phone at arm's length and look at the screen.
2. Tap **Start**, keep the phone still and slowly turn your head one way, then the other, then tilt your chin
   up and down. The text tells you which angles are still missing.
3. Look straight at the screen and tap **Finish**, then hold still for a second while a full-resolution
   photo is taken.

## Sharp textures (0.10)

* Every tracked frame gets a blur score (variance of the Laplacian, measured at a fixed 640 px scale).
* When you tap Finish, ARCore is paused and the same camera takes one maximum-quality still with CameraX.
  It is lined up with the last tracked frame by image registration (scale, shift and mirroring, found by
  normalised cross-correlation, coarse to fine), colour-matched to it, and used as an extra keyframe.
  If it can't be matched (the phone or head moved), it is skipped and the scan still finishes.
* The texture is no longer an average of all photos. Each texel takes its colour from the best photo for it:
  most front-on, most image pixels on that spot, and sharpest. Photos only blend over a narrow band where two
  are about equally good, so seams stay soft without smearing detail.

Keep the three files in the same folder when you copy them, since the OBJ refers to the MTL and the MTL to the PNG.
Units are metres, +Y is up and the face looks toward +Z (Blender: import with "Y up / -Z forward" defaults works).

## Build and install

**Android Studio (easiest):** File → Open → this folder, let Gradle sync, plug in the phone with
USB debugging on, press Run.

**Command line:** with the Android SDK installed (`ANDROID_HOME` set):

```bash
./gradlew assembleDebug          # APK at app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest      # runs the synthetic-head pipeline test
```

**GitHub:** push this folder to a GitHub repo and the included workflow
(`.github/workflows/build-apk.yml`) builds the APK; download it from the run's *Artifacts*.

## How it works

```
ARCore session (DepthMode.AUTOMATIC, largest CPU image up to 1920 px wide)
  └─ keyframe every ~9° around the head: DEPTH16 map + camera photo (JPEG) + camera pose + intrinsics
       │
       ▼   core/ (pure Kotlin, unit-tested on the JVM)
TsdfVolume      fuse all depth maps into a 4 mm truncated signed distance field around the head
SurfaceNets     extract the zero surface
MeshOps         crop to head + neck (cylinder below the chin, remove shoulder tops), keep largest piece,
                Taubin smoothing to remove depth noise
Decimator       quadric-error edge collapse down to 1500 triangles (boundary-preserving, no flips)
ChartAtlas      game-style UV layout: split the head into large islands by facing direction (face, sides,
                back, top, under the chin), flatten each, pack them with the face at ~2x texel density
ImageRegistration  line the full-resolution Finish photo up with the last tracked frame
TextureBaker    project every texel into each photo, depth-test for occlusion, take the best photo per texel
                (view angle × resolution × sharpness), fill unseen texels and pad seams
ObjWriter       OBJ (v / vt / vn / f) + MTL with map_Kd
```

Tunables (triangle count, texture size, voxel size, crop box) are in `ScanSettings`
(`app/src/main/java/com/headscan/core/HeadScanPipeline.kt`).

## Limitations

* ARCore depth is coarse (a few mm–cm of noise), so fine detail such as eyelids, ears and hair strands is
  smoothed over. The texture carries most of the likeness.
* The subject must not move during the scan; any motion blurs the fused surface.
* Areas never seen (e.g. under the chin if you never go low) are filled with the average skin colour.

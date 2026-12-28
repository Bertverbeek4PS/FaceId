# Who Is There — on-device face recognition for Android

Recognises people you enrol and speaks their names. The app uses Ray-Ban
Meta glasses or a phone camera. See [installation](INSTALL.md) and the
[user guide](USER_GUIDE.md) for setup, controls, photo tips and backups.

## Build and test

Use JDK 17, Android SDK 35 and Gradle 8.11.1. The minimum Android version is 10.
For a local build put [facenet.tflite](https://github.com/shubham0204/FaceRecognition_With_FaceNet_Android/raw/master/app/src/main/assets/facenet.tflite)
in `app/src/main/assets/`. CI downloads it automatically. The model must have
a square float32 RGB input and a single float32 embedding output.

```sh
gradle testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest
```

The Robolectric tests run without hardware. The end-to-end scenario uses real
Android views, DAT-format synthetic frames, JPEG processing, encrypted local
storage, matching and speech requests. It simulates the glasses, face detector,
embedding model, Android speech results, device key and phone camera. Separate
tests exercise image quality, eye alignment, matching, consecutive confirmations,
encrypted migration and backups, and offline command models.

### Accuracy with consented photos

Use a dedicated test phone. Obtain permission from everyone pictured; never
commit the photos. Under `Android/data/nl.bert.faceid/files/FaceAccuracy/` put
single-face JPEG or PNG files in:

```text
references/A/     at least two clear images of A
references/B/     at least two clear images of B
known/A/          new images of A, not reference images
known/B/          new images of B
unknown/          people absent from references
```

Run the following with the phone connected, then inspect the `FaceAccuracy`
tag in Logcat. Remove this **unencrypted test directory** after the run.

```sh
gradle connectedDebugAndroidTest "-Pandroid.testInstrumentationRunnerArguments.consentedFaceDataset=true"
adb logcat -d -s FaceAccuracy
```

This opt-in test runs ML Kit and the packaged model. It reports detection
failures, correct identifications, wrong names, rejects and false accepts at
each sensitivity. It does not establish universal accuracy. Calibrate on
independent photos representative of actual lighting and viewing angles.
Verify connection, colour, audio routing, battery use and recovery separately
with real glasses. DAT 0.9 exposes thermal state but not a battery percentage.

## How recognition works

- `CameraController` manages foreground capture, the remembered camera choice
  and reconnects. `GlassesCamera` converts DAT I420 to a preview and reuses
  conversion buffers. Only new frames are analysed, at most once per 320 ms.
- `FaceFinder` locates faces and aligns the eyes when available. Enrolment
  requires five consistent, well-lit, sharp photos with one face in frame.
  Each encoded JPEG is checked again before the batch is saved.
- `FaceEmbedder` standardises crops and normalises FaceNet vectors. `Matcher`
  uses the weaker of the two strongest similarities (the only similarity
  for single-photo entries). The winner must clear the sensitivity threshold
  and beat the runner-up by at least 0.05. Avoid duplicate reference images.
- `RecognitionTracker` requires two consecutive known observations or four
  unknown ones. It suppresses repeat announcements for people still in view.
  Recognition is an aid, not proof of identity.

## Storage and speech

`PeopleStore` encrypts the index, photos and embedding cache with AES-GCM
using an Android Keystore key. The app verifies imported originals from the
legacy `People` folder before deleting those originals. The previous plaintext
cache is discarded. Password-protected exports contain names and photos;
the app derives a separate key with PBKDF2-HMAC-SHA256 and a fresh salt.
Imports append by name. Uninstalling removes the device key. Export first.

Tap-to-talk is the default. Android's speech provider may use the network
despite the offline preference. Opt-in hands-free commands run locally with
[Vosk](https://alphacephei.com/vosk/models) and the Apache 2.0 English
`vosk-model-small-en-us-0.15` or Dutch `vosk-model-small-nl-0.22` model.
The first download is about 40 MiB per language and is checked against its
expected size and SHA-256 before installation. The camera and microphone
do not need a background service.

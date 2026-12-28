# Who Is There — User Guide

A simple guide to using the app. No technical knowledge needed.

---

## What this app does

Point the camera at someone, and the app says their name out loud — if you have
added them before. It is made to help you recognise people. Everything happens on
your own phone; no photos are sent anywhere.

---

## The screen

- **The big text in the middle** shows what the app sees or hears: a name, "I
  don't know this person", or a hint like "Move closer".
- **Tap the big text** at any time to hear the last thing repeated.
- **The buttons** at the bottom do everything. You can slide the row of small
  buttons left and right if they don't all fit.

---

## Everyday use: recognising people

1. Open the app. It starts looking with your last camera choice. On first use,
   it tries the glasses, then the phone camera.
2. Point the camera at a face. Hold fairly still.
3. The app speaks the person's name when it recognises them.
4. Press **Stop looking** when you are done.

The app can name several people, from left to right. It confirms each name
over two consecutive analysed frames before speaking. Once it
has said the name, it stays quiet while that person remains visible. It waits
for four consistent unknown results before saying that someone is unknown, so
one bad frame does not trigger an announcement. When a face has been gone for a
few seconds, the next appearance is treated as new.

If it says **"Move closer"** or **"No face in view"**, the camera cannot see a
face well yet — get a bit closer or aim a little differently. It will guide you.

---

## Adding a person

Do this once for each person you want the app to know.

1. Press **Add person**.
2. Aim at the person's face. When it looks good, press **Take photo**. Do this
   **5 times** — small changes of angle help.
3. When the 5 photos are done, the app asks for the name. **Say the name out
   loud** when prompted. (If it mishears, you can say it again or type it.)
4. Confirm the name. If the face already looks familiar, the app offers to
   add the photos to the existing person. Looking resumes after a successful save.

Keep just one face in view. If the photo is dark, blurry, too small, turned
away or inconsistent with the earlier photos, the shutter waits for a better
frame. If the wrong person was captured first, cancel and start over.

Tip: good light and a clear view of the face make recognition much better later.

---

## Managing the people it knows

- **Manage people** — tap a name to rename or remove that person, or choose
  **View photos** to inspect and delete a single photo. Deleting the last
  photo removes the person.
- **Reload people** — refreshes the list. Use this if you added photos to the
  phone from a computer, or if something seems out of date. It tells you how many
  people it knows.
- **Settings → Export encrypted backup** — choose a file and enter a password
  of at least 12 characters. Store the password separately. There is no recovery
  option. Export before uninstalling or changing phones.
- **Settings → Import encrypted backup** — choose your backup and enter its
  password. Photos are added by name, not replaced. Importing twice adds copies.

---

## Sensitivity

**Sensitivity** changes how sure the app must be before it says a name.

- **Relaxed** — guesses more often (may sometimes be wrong).
- **Normal** — a good balance (the default).
- **Strict / Very strict** — only says a name when it is very sure.

Press the button to cycle through the settings; the app tells you which one you
picked. Your choice is remembered.

---

## Using the Ray-Ban Meta glasses (optional)

If you have the glasses set up, you can use their camera instead of the phone's.

- Press **Camera: Phone** to switch to **Camera: Glasses**. The top of the screen
  then shows what the glasses see.
- The **first time**, the Meta AI app may pop up to connect the glasses and allow
  the camera. Just follow its prompts — it comes back to this app by itself.
- Press the button again to switch back to the phone camera.

The label on the preview shows the connection state. If frames stop for 15
seconds, the app switches to the phone and retries while visible. Tap **Keep
using phone** to stop retrying. If access was denied, grant permission and
try the camera button again. Leaving the app stops the stream. **Stop looking**
pauses recognition but leaves the preview visible.

---

## Voice commands (optional)

Tap **Voice command** once and speak when Android prompts you. Say **"Who is
this?"** to start looking or repeat an identification, or **"Take a picture"**
to take one photo while adding a person. Outside enrolment both commands identify.

By default, tap again for another command. Android
chooses the microphone and may play a single prompt tone. Automatic recognition
and spoken names do not need the microphone.

For hands-free commands select **Settings → Offline voice commands** and
choose English or Nederlands. Allow microphone access. Each language needs
a one-time download of about 40 MiB. While the app is active, say “Who is
this?” or “Take a picture”, or “Wie is dit?” or “Maak een foto” in Dutch.
Choose **Tap to speak only** to switch off continuous listening.

In **Settings → Speech and vibration**, control aiming hints, unknown-person
announcements and vibrations separately. An unchanged aiming hint is not repeated.

---

## Tips for the best results

- Good, even light on the face works best.
- Get reasonably close — a face that fills a good part of the view.
- Hold steady for a moment so the camera can focus.
- Add a few people first; the app can only name people it has been shown.

---

## Your privacy

- Face matching runs on the phone. Names, photos and recognition data are
  encrypted. Old `People` folder photos are **removed after verified import**.
  Check any migration warning for files left unencrypted.
- Offline commands use local speech processing. The Android speech prompt for
  names or tapped commands requests offline mode, but your provider may use the network.
- Removing a person does not remove copies from backups or other devices.

---

## If something isn't working

| What you see or hear | What to do |
|---|---|
| "No face in view" | Aim at the face; get a bit closer. |
| "Move closer" | Step closer or bring the camera nearer. |
| "I don't know this person" | Add them with **Add person**, or lower the sensitivity. |
| It never says any name | Press **Reload people**; make sure you have added people. |
| Glasses won't connect | Make sure they're on, awake and nearby; try the camera button again. |
| Voice does nothing | Tap **Voice command** for each request. Check that Android has a speech recognition app. |
| App says the model is missing | The app needs to be reinstalled — ask whoever set it up. |

If in doubt, close and reopen the app — it starts fresh each time.

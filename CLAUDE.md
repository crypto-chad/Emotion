# Emotion (Telegram Android fork with sound stickers)

Our code lives in `TMessagesProj/src/main/java/org/telegram/emotion/`, plus small hooks in Telegram's own classes. The backend is the separate repo `crypto-chad/emotion-backend`.

## Building

- Don't run a full local build: the laptop is old and has ~8 GB free. For a quick check that Java compiles:
  `./gradlew :TMessagesProj_App:compileAfatDebugJavaWithJavac -q` from Git Bash (the Bash tool). Not `gradlew.cmd`: it calls `bash`, which on this laptop is WSL, and fails.
- Every push to `master` builds a debug APK in GitHub Actions (`.github/workflows/build-debug-apk.yml`, ~4 min) and publishes it as release `build-<run number>`. Obtainium on the user's phone picks it up. The installed versionCode is `run number * 10 + 9`.
- Other branches aren't built automatically: `gh workflow run build-debug-apk.yml --ref <branch>`. That release becomes "latest" too, so the phone's Obtainium will offer it.

## Working in a cloud session

If you're running in a cloud environment (Linux, not the user's Windows laptop), the phone is out of reach:

- Skip "Testing on the phone" below: no adb, no `Tools/phone_test.ps1`. Don't ask for the phone's IP address.
- The laptop limits under "Building" don't apply, but the Android SDK may be missing. If the Java compile check can't run, say so and rely on the GitHub Actions build.
- Work on a branch and don't push to `master` unless the user asks. To get an APK, push the branch and start its build as described above. If you can't start it from the session, ask the user to run "Build debug APK" on that branch from the repo's Actions tab.
- A green build only shows that it compiles. End by listing what still needs checking on the phone, with the `EMOTION_TEST` tests to run, so a session on the laptop can do it. Never report phone behavior as tested.

## Testing on the phone (do this yourself, don't ask the user to test)

The user's phone (Android 16, arm64) is paired with this laptop for wireless adb. After pushing a change:

    powershell -ExecutionPolicy Bypass -File Tools/phone_test.ps1

It waits for the CI build of HEAD, installs it over Wi-Fi, opens the app, runs the tests and prints one line per result:
`EMOTION_TEST test=<name> status=<START|PASS|FAIL|DONE> | <details>`. Options: `-Tests auth,prepared,ref:3`, `-SkipInstall`, `-Commit <sha>`, `-Device <ip:port>`.

Tests (debug builds only, started by `EmotionTestReceiver`):
- `accounts`: which account slots are logged in (`test:N` runs a test on slot N; default is the selected account)
- `auth`: gets signed Mini App data from Telegram, the way the app signs in to the backend
- `prepared`: which uploaded stickers have a Telegram copy prepared on this account
- `ref`: sends the last sticker another account recorded, using that account's file reference
- `savedpacks`: fetches the account's saved packs from the backend, then reports per pack how many stickers are kept on the phone and prepared (PASS once all are)
- `browse`: fetches the first page of "Browse packs" from the backend, then reports how the account's own panel stickers split into its packs (PASS once the browse list answers)
- `newpack`: opens the new-pack dialog (with its "Public pack" option) on the top screen, to look at with a screenshot. Press Back to cancel: that creates nothing
- `resend`: sends a sticker to Saved Messages with a deliberately broken Telegram copy, as if it had expired (PASS if it goes out as a renewed copy, not an upload of the original video)
- `sound`: with that account's Saved Messages open on the phone, sends a sticker there and checks its sound keeps playing while it's sent (`soundold` does the same with the fix switched off)
- `autoplay`: with Saved Messages open, has two stickers arrive there together and checks only the newer one plays its sound, once (takes 55 s: pass `-TestTimeout 75`)
- `volume`: with a sound sticker on screen, checks the volume buttons don't start its sound, and that its sound never repeats
- `cut`: cuts 1.2 s out of a sticker kept on the phone, as the trim screen does, and checks the length of the result's picture and sound (uploads nothing)
- Each received sticker also logs a `test=sticker` line: when it was shown, and from backend or Telegram.

The tests also post their report to the account's Saved Messages. To check a new feature, add a test there: log the result with `EmotionTestLog.result(...)` and add a case to `EmotionTestReceiver`.

Other things you can do over adb: `adb logcat -d -b crash` for crashes, `adb exec-out screencap -p > file.png` for a screenshot (redirect in Bash, not PowerShell). adb is `%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe`.

When the script can't do it alone:
- Exit 2, phone not found: the script finds the phone on the Wi-Fi by itself, even after its port changes, so this means Wireless debugging is off or the phone is on another network. Ask the user to turn it on. Only if it still fails, ask for "IP address & Port" from Settings > Developer options > Wireless debugging and pass `-Device`.
- Exit 4, install failed with VERIFICATION_FAILURE: the phone is probably locked. Ask the user to unlock it.
- Only one phone: other sessions may install their own build over yours. Check `APP: versionCode` in the output before trusting a result.

Don't use `adb shell monkey` (to launch the app or otherwise): it turns on the user's auto-rotate. Launch with `am start`, as the script does. Don't change the phone's settings.

Privacy: the phone is the user's real Telegram account. Screenshots show private chats: don't commit, publish or keep them; delete them when done. Don't send anything to chats other than Saved Messages.

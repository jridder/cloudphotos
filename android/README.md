# Cloud Photos for Android

The Android version of Cloud Photos. The screens are Kotlin and Jetpack
Compose. The iCloud side is the desktop app's own helper
(`../helper/photos_helper.py`), run inside the app with
[Chaquopy](https://chaquo.com/chaquopy/) and called through
`app/src/main/python/android_bridge.py`. A fix to the helper reaches both
apps.

What it does so far:

- signs in with an Apple ID and the two-factor code
- shows the library newest first, grouped by month, with video lengths and favorites
- shows albums: the smart ones (Favorites, Screenshots, Videos, Live…), your own, and Recently Deleted
- opens photos full screen and swipes between them
- plays videos, and the motion part of Live Photos
- favorites, deletes (to Recently Deleted), recovers, and deletes for good
- edits photos with the desktop app's sliders, Looks and crop/rotate, and saves the result as a new "(Edited)" copy
- shares an original, and saves one to the phone (Pictures › Cloud Photos)
- imports from the phone, using the + button or "Add to iCloud Photos" in other apps' Share menus
- uploads the phone's camera roll in the background, like iCloud Photos on an iPhone (menu › Upload from This Phone)
- remembers the library, so later launches only ask iCloud what changed
- puts iCloud Drive in the phone's Files app and every app's open and save screens, through the separate iCloud Drive app

Camera uploads use WorkManager. A content trigger fires when the camera
saves something, and a 15-minute periodic job catches anything the
trigger misses. Files are read with `MediaStore.setRequireOriginal`, so
they keep their GPS data. iCloud reports a file it already has as a
duplicate, so it never adds a second copy.

Videos and Live Photos stream Apple's smaller H.264 copy (`resVidMed`,
which the helper's `urls` returns with `stream`), not the original. Any
phone can decode that copy, and it uses less data. An iPhone original can
be 10-bit Dolby Vision HEVC, which some decoders can't play.

Some HEVC decoders, the emulator's among them, can't read iPhone HEICs.
When that happens, Share sends the HEIC itself, and an edit is saved
from Apple's large JPEG preview instead of the original.

## Building

You need:

- JDK 17 or newer
- the Android SDK with platform 37.1 and NDK 30
- Python 3.13 on the build machine, which Chaquopy needs; `uv python install 3.13` works
- Rust with the `aarch64-linux-android` and `x86_64-linux-android` targets, plus `maturin`

```
wheels/build-pydantic-core.sh      # once: pydantic-core for Android, into wheels/dist
./gradlew assembleDebug            # app/build/outputs/apk/debug/CloudPhotos-debug.apk
                                   # drive/build/outputs/apk/debug/iCloudDrive-debug.apk
./gradlew assembleRelease -Pabis=arm64-v8a   # phone-only release builds
```

Release builds are signed with the key in
`~/.config/android-signing/cloudphotos-release.properties` (`storeFile`,
`storePassword`, `keyAlias`, `keyPassword`), or the file
`CLOUDPHOTOS_SIGNING` names. Without it they fall back to the debug key.
Both apps must be signed with the same key, because Cloud Photos only lets
apps signed with its own key use iCloud Drive. Keep that key backed up:
an update signed with a different key won't install over the published
apps.

The build looks for Python 3.13 in uv's folder or at `/usr/bin/python3.13`. To use
another one, set `CHAQUOPY_BUILD_PYTHON`.

### Why pydantic-core is built here

pyicloud's Photos code needs pydantic, and pydantic-core has no Android
builds on PyPI or in Chaquopy's index. `wheels/build-pydantic-core.sh`
cross-compiles it with maturin against Chaquopy's Python 3.13. It then
renames the compiled module to the `-linux-android.so` suffix that
Android's Python imports.

Chaquopy's newest cryptography is 42.0.8, but pyicloud asks for 44 or
newer. pyicloud only uses AES-GCM, elliptic-curve keys and hashing, which
42 has. So `app/build.gradle.kts` installs a pinned set of packages
(the set icloud-linux runs) with `--no-deps`, instead of letting pip
resolve them. When you upgrade pyicloud, update that list too.

iCloud Drive comes as a second, small app, "iCloud Drive" (`drive/`,
package `com.jridder.iclouddrive`), so that it appears under that name in
the Files app. Google's Files app names an app's documents provider after
the app, and when tapped only launches the app. The iCloud Drive app is a
front: its `DocumentsProvider` passes every request to Cloud Photos'
`DriveService.kt`, a plain content provider guarded by a signature
permission (`com.jridder.cloudphotos.permission.ICLOUD_DRIVE`), so only
apps signed with the same key can use it. Cloud Photos keeps the one
sign-in and runs `app/src/main/python/drive_helper.py`. Tapping iCloud
Drive in Google's Files app, or the iCloud Drive icon, opens it in
Android's own file browser (DocumentsUI), which can browse it.

Folders list in the background, so the Files app shows a spinner and
then the items. A file downloads when it's opened and stays cached (up to
2 GB). A file saved from another app uploads when that app closes it,
replacing the old version the way icloud-linux does; the old one goes to
iCloud Drive's Recently Deleted. Apple only looks up folders by id, so
files are found through their folder's listing. Drive calls run on their
own threads, so browsing doesn't wait behind a photo scan. Thumbnails
appear only for photos already downloaded.

Build and install both: `./gradlew :app:assembleDebug :drive:assembleDebug`,
then `adb install` `app/build/outputs/apk/debug/CloudPhotos-debug.apk` and
`drive/build/outputs/apk/debug/iCloudDrive-debug.apk`.

## Testing without an Apple account

Debug builds use a fake library when one is in the app's files:

```
python3 ../tests/make_fake_library.py /tmp/fake 300
sed -i 's|file:///tmp/fake|file:///data/user/0/com.jridder.cloudphotos/files/fake|g' /tmp/fake/library.json
adb push /tmp/fake /data/local/tmp/ && adb shell chmod -R a+rX /data/local/tmp/fake
adb shell run-as com.jridder.cloudphotos cp -r /data/local/tmp/fake files/fake
```

In the fake library, any password works except `wrong`, and the code is
`123456`. A `drive/` folder in the fake library stands in for iCloud
Drive (folders and files, ids are their paths). The generator's `clip.mov` is random bytes. To test playback,
replace it with a real clip, for example from
`ffmpeg -f lavfi -i testsrc2=size=1280x720 -t 4 -c:v libx264 -pix_fmt yuv420p clip.mov`. Delete `files/fake` to go back to iCloud.

To load pyicloud and everything it needs on a device without signing in,
run this and check logcat for `selftest OK`:

```
adb shell am start -n com.jridder.cloudphotos/.MainActivity --ez selftest true
```

## Installing on a phone

Turn on USB debugging, connect the phone, and run:

```
./gradlew installDebug
```

You can also copy `CloudPhotos-debug.apk` (in `app/build/outputs/apk/debug/`) to the
phone and open it. The phone
will ask you to allow installs from that source.

The app talks to Apple's iCloud.com web service, as the desktop app does.
It isn't an Apple app, and Apple can change that service without warning.

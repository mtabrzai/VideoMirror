# Releasing

## Raise the version

In [gradle.properties](../gradle.properties), raise `appVersion` and `appVersionCode`. Phones, TVs and
stores refuse a code that isn't higher than the last one.

## Sign the apps

Android only installs an update if it's signed with the same key as the app that's already there. Keep
`videomirror.p12` and its password somewhere safe, such as a password manager. **If they're lost,
everyone has to uninstall the app before they can install a new version. If someone else gets them,
they can make updates that look like yours.** Never put them in this repository.

To let GitHub build signed apps, add two secrets once. On GitHub, open **Settings → Secrets and
variables → Actions → New repository secret**:

| Name | Value |
|---|---|
| `VM_KEYSTORE_BASE64` | The text that `base64 -w0 videomirror.p12` prints (on a Mac: `base64 -i videomirror.p12`) |
| `VM_KEYSTORE_PASSWORD` | The password |

Then open **Actions → Release → Run workflow**. The signed APK files, for installing directly, and the
AAB file, for Google Play, are at the bottom of the finished run. To offer the new version to everyone,
save the APK files as `apk/videomirror-tv.apk` and `apk/videomirror-phone.apk` and push them. The
[README](../README.md#install) links there, and GitHub checks that they're signed with the right key.

On your own computer:

```bash
VM_KEYSTORE=/path/to/videomirror.p12 VM_KEYSTORE_PASSWORD=… ./gradlew :tv:assembleRelease :phone:assembleRelease
```

## Installing from files, from 2027 on

Google is introducing [developer verification](https://developer.android.com/developer-verification/guides)
for phones. Since September 30, 2026 it covers several app stores in Brazil, Indonesia, Singapore and
Thailand. In 2027 Google plans to extend it to all apps on certified Android devices, everywhere. The
phone app will then need one of these:

- **A free account for [limited distribution](https://support.google.com/android-developer-console/answer/17131204).**
  No ID check, and up to 50 phones that you add one by one. It only accepts app names that Android has
  never seen, so change `applicationId` in [phone/build.gradle.kts](../phone/build.gradle.kts) and
  register the new name before anyone installs the app.
- **A full account**, with an ID check, for any number of phones. You also need one for Google Play.
- **Nothing from you, but more steps for everyone else.** Android lets people install unregistered apps
  through an "advanced flow", with a wait of 24 hours the first time.

Fire TVs don't come with Google's services, so this doesn't affect the TV app.

## Going to the stores

The apps already meet the technical rules that `scripts/check_release.py` checks. What's left needs you:

- **Accounts** for [Google Play](https://play.google.com/console) and the
  [Amazon Appstore](https://developer.amazon.com/apps-and-games).
- **A privacy policy** on a web page, because the phone app uses the camera and microphone. The facts
  are in the [README](../README.md#privacy).
- **Listing texts and screenshots.**
- **A license** for this repository, if you want others to use the code. Version 1 named MIT in its
  package file, but there has never been a license file.
- **A decision about Vega OS.** Amazon's newest sticks can't run Android apps.

When Google Play asks for API 37, add the `ACCESS_LOCAL_NETWORK` permission before raising `targetSdk`.
Without it, Android 17 blocks apps from reaching the TV.

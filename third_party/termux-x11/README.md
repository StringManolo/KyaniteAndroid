# Termux:X11 (GPL-3.0)

Kyanite Desktop uses the X server of [Termux:X11](https://github.com/termux/termux-x11):

* `arm64-v8a/libXlorie.so`, `armeabi-v7a/libXlorie.so` - the prebuilt server, extracted unmodified from the
  Termux:X11 release APK (they match the sources below). `bash/fetch-gui.sh` verifies them against `SHA256SUMS`
  and puts them in `jniLibs`.
* `app/src/main/java/com/termux/x11/` - Java sources copied from `lorie/src/main/java` of the same version
  (LorieView, the touch / keyboard input classes, CmdEntryPoint) with these changes: no Activity or preference
  screen (`MainActivity` is a plain host, `Prefs` is a fixed preference set), no notifications, the server
  entry point reads the library path and application id from the environment.
* `x11stub/` - the compile-only hidden-API stubs from `shell-loader/stub`.

Termux:X11 is licensed GPL-3.0 (`LICENSE` here); this app is distributed under the same terms, with these sources.
To update: replace the two `.so` files with the ones of a newer release, copy the Java files again, re-apply the changes
above, update `SHA256SUMS`.
Check that every native method `libXlorie.so` registers (RegisterNatives in `JNI_OnLoad`, one table per class: `LorieView`,
`LorieView$CriticalNativeProbe`, `MainActivity`, `CmdEntryPoint`) is declared in the matching Java class here; a missing one
makes the X server abort with exit 134 (`NoSuchMethodError` in `System.load`). `MainActivity` needs
`nativeSetLaunchWindowingModeFreeform(Object)`. `nativeInit` also looks up, on `MainActivity`, `clientConnectedStateChanged()` and the
`long lastServerHeartbeat` field (a missing one aborts the app with SIGABRT), and on `LorieView` the `activity` field and the
`resetIme`, `setRendererViewport`, `requestClipboard`, `setClipboardText` and `onSyncReply` methods.

# Xposed entry & self-hooked status probes
-keep class io.github.twtwilight.sponsorskipper.xposed.XposedEntry { *; }
-keep class io.github.twtwilight.sponsorskipper.xposed.ModuleStatus { *; }

# Manifest components & cross-process launch targets
-keep class io.github.twtwilight.sponsorskipper.ui.SettingsActivity { *; }
-keep class io.github.twtwilight.sponsorskipper.ipc.SponsorBridgeProvider { *; }

# Native JNI libraries (DexKit + ONNX Runtime)
-keep class org.luckypray.dexkit.** { *; }
-keep class ai.onnxruntime.** { *; }

# Coroutines reflection safety
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}

-dontwarn de.robv.android.xposed.**
-dontwarn org.jetbrains.annotations.**
-dontwarn java.lang.instrument.**
-dontwarn sun.misc.Unsafe

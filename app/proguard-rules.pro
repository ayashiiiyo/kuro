# Preserve Parcelables and Bundleables for Binder IPC (MediaController <-> PlaybackService)
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}
-keepclassmembers class **$CREATOR {
    *;
}
-keepclassmembers class * implements androidx.media3.common.Bundleable {
    public static final ** CREATOR;
}

# Keep attributes for reflection and serialization
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# R8 DEX compaction and debug log stripping for smaller release APKs
-allowaccessmodification
-repackageclasses 'kuro.p'
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# Media3 & Android Support (Consumer rules are packaged with Media3 AARs)
-dontwarn androidx.media3.**
-dontwarn android.support.v4.media.**

# NewPipeExtractor: the app only touches ServiceList.YouTube,
# StreamInfo.getInfo, CommentsInfo.getInfo and MediaFormat, all through
# direct references (no reflection over extractor classes anywhere in
# app/src), so R8 reachability already protects everything actually used.
# Keep only class names as a safety net and let members shrink/obfuscate;
# in particular ServiceList no longer pins every other service
# (SoundCloud/PeerTube/Bandcamp/mediaCCC fields and their constructors),
# so unused services can be tree-shaken. The old blanket
# "-keep class * extends StreamingService { public <init>(...); }" is gone
# for the same reason: service constructors are referenced directly from
# ServiceList's <clinit>, which reachability covers.
# Remainder: dropping the youtube.** name keep entirely (letting unused
# YouTube extractors shrink away) should wait for a release-build smoke
# test of stream resolve + comments on device.
-dontwarn org.schabi.newpipe.extractor.**
-keep class org.schabi.newpipe.extractor.NewPipe
-keep class org.schabi.newpipe.extractor.ServiceList
-keep class org.schabi.newpipe.extractor.StreamingService
-keep class org.schabi.newpipe.extractor.services.youtube.**

# NanoJSON & Jsoup: extractor uses NanoJSON through direct references
# only, so keep class names and let unused members shrink.
-dontwarn com.grack.nanojson.**
-keep class com.grack.nanojson.**
-dontwarn org.jsoup.**

# Mozilla Rhino: do NOT narrow these without a device test of the YouTube
# cipher decipher path. Rhino defines its standard objects reflectively
# (ScriptableObject.defineClass scans Native* / typedarrays / json classes
# for @JSConstructor/@JSFunction methods, hence -keepattributes
# *Annotation* above) and loads the VMBridge implementation by
# Class.forName. Obfuscating or shrinking those members breaks decipher,
# i.e. playback. Unused debugger/tools classes still shrink because they
# are not listed here.
-dontwarn org.mozilla.javascript.**
-keep class org.mozilla.javascript.Context { *; }
-keep class org.mozilla.javascript.ContextFactory { *; }
-keep class org.mozilla.javascript.Scriptable { *; }
-keep class org.mozilla.javascript.ScriptableObject { *; }
-keep class org.mozilla.javascript.IdScriptableObject { *; }
-keep class org.mozilla.javascript.Function { *; }
-keep class org.mozilla.javascript.BaseFunction { *; }
-keep class org.mozilla.javascript.Native* { *; }
-keep class org.mozilla.javascript.regexp.** { *; }
-keep class org.mozilla.javascript.typedarrays.** { *; }
-keep class org.mozilla.javascript.json.** { *; }
-keep class org.mozilla.javascript.VMBridge { *; }
-keep class org.mozilla.javascript.jdk15.** { *; }
-keep class org.mozilla.javascript.jdk18.** { *; }
-keep class * extends org.mozilla.javascript.VMBridge { *; }
-dontwarn com.google.protobuf.**

# OkHttp & Okio (Consumer rules are packaged with OkHttp)
-dontwarn okhttp3.**
-dontwarn okio.**

# Kuro App Models & Auth Bridge: models are (de)serialized by hand with
# org.json string keys and referenced directly everywhere; there is no
# reflection-based serializer in the app. Keep class names only and let
# unused data-class members (copy/componentN/...) shrink. Enum
# valueOf(name) lookups (e.g. HomeSectionType) use the declared constant
# name string, which R8 does not rewrite.
-keep class com.ayashii.kuro.data.model.**
-keep class com.ayashii.kuro.data.auth.UserAccount
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Kuro Native Core (Rust JNI): the .so exports plain JNI symbols
# (Java_com_ayashii_kuro_data_native_KuroNativeCore_* in kuro-core/src/lib.rs,
# no RegisterNatives), so the class name and native method names must
# survive. keepclasseswithmembernames covers exactly that; the old blanket
# "-keep class ...native.** { *; }" was redundant (KuroNativeCore is the
# only class in the package) and pinned every member.
-keepclasseswithmembernames class com.ayashii.kuro.data.native.KuroNativeCore {
    native <methods>;
}

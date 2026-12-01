# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile
# LuaJ loads parts of its runtime dynamically; keep its public runtime classes intact.
-keep class org.luaj.vm2.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Optional LuaJ integrations not shipped on Android: JSR-223 and LuaJC/BCEL.
# These references are not used by the app's Lua interpreter path.
-dontwarn javax.script.**
-dontwarn org.apache.bcel.**
# Compile-time annotations referenced by the transitive Tink dependency.
-dontwarn com.google.errorprone.annotations.**

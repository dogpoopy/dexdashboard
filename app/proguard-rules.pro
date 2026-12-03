# Add project specific ProGuard rules here.
# Shizuku API and the shell service it hosts
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.api.** { *; }
-keep class com.dexdashboard.shell.** { *; }
-keepclassmembers class * implements android.os.IInterface { *; }

# HiddenApiBypass calls VMRuntime through stubs
-keep class org.lsposed.hiddenapibypass.** { *; }
-dontwarn org.lsposed.hiddenapibypass.**

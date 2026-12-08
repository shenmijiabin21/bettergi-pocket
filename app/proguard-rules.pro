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

# 百度移动统计 SDK 自带混淆，保留其类及成员。
-keep class com.baidu.mobstat.** { *; }
-keep class com.baidu.bottom.** { *; }

# Shizuku 用 APK 的 dex 直接加载 shell 端的输入服务，必须保留类名、无参构造和 AIDL Stub。
-keep class com.bettergi.pocket.shizuku.ShizukuInputService { public <init>(); *; }
-keep class com.bettergi.pocket.shizuku.IShizukuInput { *; }
-keep class com.bettergi.pocket.shizuku.IShizukuInput$Stub { *; }
-keep class com.bettergi.pocket.shizuku.IShizukuInput$Stub$Proxy { *; }
-keep class rikka.shizuku.** { *; }

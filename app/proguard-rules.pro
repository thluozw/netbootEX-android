-keep class go.** { *; }
-keep class com.sky22333.netboot.core.** { *; }
-keep class com.sky22333.netboot.root.RootBrokerMain {
    public static void main(java.lang.String[]);
}
-dontwarn org.jetbrains.annotations.**

# LAN import sources load protocol implementations reflectively and through slf4j's binder.
-keep class jcifs.smb.** { *; }
-keep class com.jcraft.jsch.** { *; }
-keep class org.apache.commons.net.** { *; }
-keep class org.slf4j.** { *; }
-dontwarn jcifs.**
-dontwarn javax.servlet.**
-dontwarn org.bouncycastle.**
-dontwarn com.jcraft.jsch.**
-dontwarn org.apache.commons.net.**
-keepclassmembers class * implements com.sky22333.netboot.data.MediaProgress {
    public boolean onProgress(int, long, long);
}

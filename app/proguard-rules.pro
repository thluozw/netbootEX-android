-keep class go.** { *; }
-keep class com.thluozw.netbootEX.core.** { *; }
-keep class com.thluozw.netbootEX.root.RootBrokerMain {
    public static void main(java.lang.String[]);
}
-dontwarn org.jetbrains.annotations.**

# LAN import sources: smbj (SMB2/3), JSch (SFTP) and commons-net (FTP) reach into providers
# and reflection-based helpers, so keep their public surface intact for release builds.
-keep class com.hierynomus.** { *; }
-keep class net.engio.mbassy.** { *; }
-keep class com.jcraft.jsch.** { *; }
-keep class org.apache.commons.net.** { *; }
-keep class org.slf4j.** { *; }
-dontwarn com.hierynomus.**
-dontwarn org.bouncycastle.**
-dontwarn net.engio.mbassy.**
-dontwarn com.jcraft.jsch.**
-dontwarn org.apache.commons.net.**
-dontwarn javax.naming.**
-keepclassmembers class * implements com.thluozw.netbootEX.data.MediaProgress {
    public boolean onProgress(int, long, long);
}

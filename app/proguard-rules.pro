# SPDX-FileCopyrightText: 2026 amurcanov
# SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

-keep class net.schmizz.sshj.** { *; }
-dontwarn net.schmizz.sshj.**
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-keep class org.slf4j.** { *; }
-dontwarn org.slf4j.**
-keep class net.i2p.crypto.eddsa.** { *; }
-dontwarn net.i2p.crypto.eddsa.**
-dontwarn sun.security.x509.**
-dontwarn com.hierynomus.**

# «Раздать VPN»: Android's app_process starts this class by its name, which is a constant of the core (rust-client adb.rs)
-keep class com.csqtt.client.ShareHelper { public static void main(java.lang.String[]); }
# named by a package of its own (share-loan/)
-keep class com.csqtt.client.ShareLoan { public <init>(); }

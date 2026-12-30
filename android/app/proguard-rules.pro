# Keep Google Tink (used by EncryptedSharedPreferences) completely intact against R8 reflection stripping
-keep class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**

# Keep OkHttp / Okio safe
-dontwarn okhttp3.**
-dontwarn okio.**

# Humera Production ProGuard / R8 Rules (Strictly No Firebase)

# Keep line numbers & source files for clean crash diagnostics
-keepattributes SourceFile,LineNumberTable
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*

# Preserve Room entities, DAOs, and generated database implementation
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }

# Preserve Android Services and Activities declared in AndroidManifest.xml
-keep class com.example.MainActivity { *; }
-keep class com.example.service.** { *; }
-keep class com.example.accessibility.** { *; }
-keep class com.example.screen.capture.** { *; }

# Preserve BuildConfig
-keep class com.example.BuildConfig { *; }

# OkHttp optional platform warnings
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

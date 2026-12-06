# Humera Production ProGuard / R8 Rules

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

# Preserve BuildConfig and App Check resources
-keep class com.example.BuildConfig { *; }

# Firebase AI Logic & App Check
-keep class com.google.firebase.ai.** { *; }
-keep class com.google.firebase.appcheck.** { *; }
-dontwarn com.google.firebase.**

# Native Godot, managed mods, FMOD, the TLS PAL and archive JNI call Java by name.
-keep class com.godot.game.** { *; }
-keep class org.godotengine.** { *; }
# The manifest stores plugin class names as metadata, not component declarations.
-keep class * extends org.godotengine.godot.plugin.GodotPlugin { *; }
-keep class org.fmod.** { *; }
-keep class net.dot.android.** { *; }
-keep class me.zhanghai.android.libarchive.** { *; }
-keep class top.apricityx.workshop.workshop.AndroidZstdBridge { *; }

# JavaSteam instantiates services and messages reflectively. Preserve the wire
# names, constructors and accessors on reachable types, not every Steam schema.
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,SourceFile,LineNumberTable
-keepnames class in.dragonbra.javasteam.**
-keepclassmembers class in.dragonbra.javasteam.** { <init>(...); }
-keepclassmembers class in.dragonbra.javasteam.rpc.service.** { public *; }
-keepclassmembers class * extends com.google.protobuf.GeneratedMessage { *; }
-keepclassmembers class * extends com.google.protobuf.GeneratedMessage$Builder { *; }
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite { <fields>; }
-keepclassmembers enum in.dragonbra.javasteam.** { *; }

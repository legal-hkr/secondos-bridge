# The bridge's R8 rules. kotlinx.serialization and coroutines bring their own.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# The platform's classes compiled against framework.jar are the watch's own at run time
-dontwarn android.app.timedetector.**
-dontwarn android.app.timezonedetector.**
-dontwarn android.os.SystemProperties
-dontwarn android.os.TimestampedValue

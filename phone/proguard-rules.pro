# The phone app's R8 rules. The libraries (kotlinx.serialization, Navigation 3, CameraX) bring their own.

# Stack traces stay readable enough to report
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Reproducible builds, as the family: R8 9.5 narrows this parameter in some runs and not others.
-keep class kotlinx.coroutines.flow.FlowKt__LimitKt {
    *** *emitAbort*(...);
}

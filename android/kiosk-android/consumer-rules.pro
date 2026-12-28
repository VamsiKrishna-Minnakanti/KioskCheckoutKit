# Keep only serialization entry points required by kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class io.kioskcheckoutkit.core.** {
    *** Companion;
}

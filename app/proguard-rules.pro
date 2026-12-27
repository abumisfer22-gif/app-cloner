# apksig reads these annotated ASN.1 classes by reflection
-keep class com.android.apksig.internal.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-dontwarn **

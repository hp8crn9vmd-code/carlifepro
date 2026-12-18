# QA-33: the rules an app gets from AGP's proguard-android-optimize.txt that matter for plain Kotlin/JVM code, plus the
# driver's entry point. The SDK ships no consumer rules and needs none: nothing in it is reached by reflection.
-allowaccessmodification
-keepattributes AnnotationDefault,EnclosingMethod,InnerClasses,RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,RuntimeVisibleTypeAnnotations,Signature
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-dontwarn android.**
-keep class carlife.phone.sdk.QA33DriverKt { public static void main(java.lang.String[]); }

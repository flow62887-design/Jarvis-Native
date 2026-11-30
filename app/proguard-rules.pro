# Keep the default ProGuard rules; no custom rules needed for the skeleton.
# The Moonshine JNI classes (ai.moonshine.voice.*) and the ONNX Runtime jar
# are kept by their own rules; add -keep rules here if R8 strips them.
-keep class ai.moonshine.voice.** { *; }
-keep class com.jarvisvoice.app.moonshine.** { *; }

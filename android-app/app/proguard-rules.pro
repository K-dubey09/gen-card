# Keep Tesseract4Android JNI surface intact.
-keep class cz.adaptech.tesseract4android.** { *; }

# PDFBox Android port accesses resources by name.
-keep class com.tom_roush.pdfbox.** { *; }
-dontwarn com.tom_roush.pdfbox.**
-dontwarn org.apache.commons.logging.**

# WorkManager
-keep class androidx.work.** { *; }

# The ANT library is reached partly by reflection (AntDebug.acquireAntPlus) and passes parcelables across processes.
-keep class com.dsi.ant.** { *; }
# mapsforge reads its files through plain classes; nothing to gain from renaming them.
-keep class org.mapsforge.** { *; }
-dontwarn org.mapsforge.**
-dontwarn com.dsi.ant.**
-dontwarn org.xmlpull.**
-dontwarn net.sf.kxml2.**

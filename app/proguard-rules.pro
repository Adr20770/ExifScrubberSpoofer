# Gehärtete R8 / ProGuard-Regeln für Release-Builds (Debug bleibt unminifiziert)

# --- Optimierung, Verschleierung, Verkleinerung ---
-optimizationpasses 5
-allowaccessmodification
-repackageclasses 'o'
-renamesourcefileattribute SourceFile
-obfuscationdictionary obfuscation-dictionary.txt
-classobfuscationdictionary obfuscation-dictionary.txt
-packageobfuscationdictionary obfuscation-dictionary.txt

# Nur Attribute behalten, die Android/Libraries zur Laufzeit wirklich brauchen.
# LineNumberTable bleibt für lesbare Stacktraces mit Mapping-Datei erhalten;
# der ursprüngliche Dateiname wird durch "SourceFile" ersetzt.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,LineNumberTable,SourceFile,AnnotationDefault

# Debug-/Info-Logs im Release vollständig entfernen (weniger Angriffsfläche, kein Log-Leak).
# Log.w und Log.e bleiben für echte Fehlerdiagnose erhalten.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int wtf(...);
}

# --- Android-Manifest-Komponenten (werden vom Framework reflektiv erzeugt) ---
-keep public class * extends android.app.Activity { public <init>(); }
-keep public class * extends android.app.Service { public <init>(); }
-keep public class * extends android.content.BroadcastReceiver { public <init>(); }
-keep public class * extends android.content.ContentProvider { public <init>(); }
-keep public class * extends androidx.fragment.app.Fragment { public <init>(); }
-keep public class * extends android.app.Application { public <init>(); }
-keep public class * extends android.view.View { public <init>(...); }

# --- App-Datenklassen mit JSON-Reflexion (Feldnamen müssen erhalten bleiben) ---
-keep class com.ADR20770.exifscrubberspoofer.CustomPreset { *; }
-keep class com.ADR20770.exifscrubberspoofer.ScrubHistoryItem { *; }

# --- osmdroid nutzt Reflexion für Tile-Quellen/Konfiguration ---
-keep class org.osmdroid.** { *; }
-dontwarn org.osmdroid.**

# --- ML Kit / Firebase / GMS: Consumer-Regeln der AARs greifen; nur fehlende optionale Klassen ignorieren ---
-dontwarn com.google.firebase.**
-dontwarn com.google.android.gms.**
-dontwarn com.google.mlkit.**
-keep public class * extends java.lang.Exception

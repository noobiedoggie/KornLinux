# Les noms restent lisibles dans le journal, et le code natif retrouve ses classes.
-dontobfuscate
-keep class com.termux.** { *; }
# Lancés par Shizuku dans un autre processus, par leur nom.
-keep class org.kornlinux.PerformanceService { *; }
-keep class org.kornlinux.IPerformance** { *; }
-keep class rikka.shizuku.** { *; }

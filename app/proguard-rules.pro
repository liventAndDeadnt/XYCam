# Keep Kotlin metadata and coroutines internals needed at runtime
-dontwarn kotlinx.coroutines.**

# Strip verbose debug logs in release builds for size and performance
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}

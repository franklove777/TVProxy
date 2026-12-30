# Keep sing-box gomobile bindings
-keep class io.nekohasekai.libbox.** { *; }
-keep class go.** { *; }
-dontwarn io.nekohasekai.libbox.**

# Keep NanoHTTPD & OkHttp
-keep class fi.iki.elonen.** { *; }
-dontwarn okhttp3.**

# Keep sing-box gomobile bindings (singbox flavor)
-keep class io.nekohasekai.libbox.** { *; }
-keep class go.** { *; }
-dontwarn io.nekohasekai.libbox.**

# Keep mihomo / clash-meta bindings (mihomo flavor)
-keep class com.metacubex.mihomo.** { *; }
-keep class com.github.kr328.clash.core.** { *; }
-keep class mihomo.** { *; }
-dontwarn com.metacubex.mihomo.**
-dontwarn com.github.kr328.clash.core.**
-dontwarn mihomo.**

# Keep NanoHTTPD & OkHttp
-keep class fi.iki.elonen.** { *; }
-dontwarn okhttp3.**

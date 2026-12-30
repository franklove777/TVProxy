Place the compiled Mihomo (Clash.Meta) Android core AAR (`mihomo.aar` or `libclash.aar`) in this directory:
  app/src/mihomo/libs/mihomo.aar

If your Mihomo integration uses standalone native `.so` libraries, place them under:
  app/src/mihomo/jniLibs/<abi>/

Only the `mihomo` product flavor (`mihomoDebug` / `mihomoRelease`) compiles and packages files from this directory, keeping it completely isolated from `singbox`'s `libbox.aar`.

Notes:
- After placing your target Mihomo AAR, verify or adjust the entry method calls in
  `app/src/mihomo/java/com/tvproxy/app/vpn/MihomoPlatformBridge.kt` (`MihomoCoreBinding`)
  to match the exact package/method signatures exported by your AAR.

Place the compiled sing-box Android AAR (`libbox.aar`) in this directory:
  app/src/singbox/libs/libbox.aar

Only the `singbox` product flavor (`singboxDebug` / `singboxRelease`) compiles and packages files from this directory.
Large `.aar` binaries are ignored in `.gitignore` and built automatically by GitHub Actions (`.github/workflows/build-singbox.yml`).

Matched sing-box version for `LibboxPlatformBridge.kt`:
  SagerNet/sing-box v1.12.25 (gomobile/gobind v0.1.8, JDK 17)

How to build `libbox.aar` locally:
  git clone --depth 1 --branch v1.12.25 https://github.com/SagerNet/sing-box.git
  cd sing-box
  go install -v github.com/sagernet/gomobile/cmd/gomobile@v0.1.8
  go install -v github.com/sagernet/gomobile/cmd/gobind@v0.1.8
  go run ./cmd/internal/build_libbox -target android
  # Copy the generated libbox.aar into app/src/singbox/libs/libbox.aar

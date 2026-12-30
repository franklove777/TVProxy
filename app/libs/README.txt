Place the compiled sing-box Android AAR (`libbox.aar`) in this directory (`app/libs/libbox.aar`).

You can build `libbox.aar` from SagerNet/sing-box using gomobile:
  git clone https://github.com/SagerNet/sing-box.git
  cd sing-box
  go run ./cmd/internal/build_libbox -target android

Or extract `libbox.aar` from the official `SagerNet/sing-box-for-android` release artifacts.

TVProxy uses Android Product Flavors (`singbox` and `mihomo`) to keep core libraries isolated:

- Sing-box core (`libbox.aar`):
  Place in `app/src/singbox/libs/libbox.aar` (see `app/src/singbox/libs/README.txt`).

- Mihomo core (`mihomo.aar` / `libclash.aar`):
  Place in `app/src/mihomo/libs/mihomo.aar` (see `app/src/mihomo/libs/README.txt`).

- Common core-agnostic local jars/aars (optional):
  Place in `app/libs/common/`.

MODDIR="${0%/*}"
[ -x "$MODDIR/bin/arm64-v8a/vector-kpmctl" ] && "$MODDIR/bin/arm64-v8a/vector-kpmctl" disable
rm -rf /data/adb/lspd

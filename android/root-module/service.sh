#!/system/bin/sh

MODDIR="${0%/*}"
DATADIR=/data/adb/runtime_analysis_service
if [ ! -e "$DATADIR" ] && [ -d /data/adb/lsposed_mcp ]; then
    mv /data/adb/lsposed_mcp "$DATADIR" || exit 1
fi
export LSPOSED_MCP_MODULE_DIR="$MODDIR"
mkdir -p "$DATADIR"
chmod 700 "$DATADIR"

crashes=0
while [ ! -f "$MODDIR/disable" ]; do
    started="$(date +%s)"
    mode=""
    if [ -f "$DATADIR/safe_mode" ]; then
        mode="--safe-mode"
    fi
    /system/bin/app_process -Djava.class.path="$MODDIR/agent.apk" /system/bin \
        --nice-name=RuntimeService dev.runtime.service.AgentMain "$mode" \
        >> "$DATADIR/agent.log" 2>&1
    finished="$(date +%s)"
    if [ "$((finished - started))" -lt 10 ]; then
        crashes="$((crashes + 1))"
    else
        crashes=0
    fi
    if [ "$crashes" -ge 5 ]; then
        touch "$DATADIR/safe_mode"
        sleep 30
    else
        sleep 2
    fi
done

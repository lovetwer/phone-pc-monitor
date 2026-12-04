#!/system/bin/sh
# MonitorX boot autostart fallback (Magisk service.d): ignores Flyme autostart restrictions.
while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 2; done
sleep 8
am start -n com.desk.monitorx/.MainActivity >/dev/null 2>&1

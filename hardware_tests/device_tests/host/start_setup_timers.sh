# Run as root from the deployed folder: sh start_setup_timers.sh MONITOR_ADDRESS
# Runs setup_timers.py as a service, for up to 48 h. The normal fixture stays off until it ends.
# S needs timers/wifi.txt: network name, then password. Results are in timers/.
[ -n "$1" ] || { echo "give the monitor's address"; exit 1; }
B=/run/current-system/sw/bin; D=$PWD
mkdir -p timers
[ -f timers/queue.json ] || echo '["T1","T2","T3","S"]' > timers/queue.json
systemctl stop airslice-test-beacon; $B/hciconfig hci0 down
systemd-run --unit=setup-timers --collect --property=RuntimeMaxSec=172800 \
  --property=ExecStopPost="$B/systemctl start airslice-test-beacon" --working-directory="$D" --setenv=PATH=$B \
  --property=StandardOutput=append:$D/timers/runner.log --property=StandardError=append:$D/timers/runner.log \
  $B/python3 launch.py setup_timers.py "$1" timers

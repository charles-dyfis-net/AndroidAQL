# Run as root from the deployed folder: sh start_private_simulator.sh ZERO_SECONDS
B=/run/current-system/sw/bin
systemctl stop airslice-test-beacon; $B/hciconfig hci0 down
systemd-run --unit=private-simulator --collect --property=RuntimeMaxSec=14400 \
  --property=ExecStopPost="$B/systemctl start airslice-test-beacon" --working-directory="$PWD" \
  --setenv=PATH=$B --setenv=ZERO_SECONDS="$1" $B/python3 launch.py private_simulator.py

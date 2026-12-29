# Run as root from the deployed folder, secrets on standard input: sh run_sessions.sh ADDRESS FOLDER SESSION...
# The normal fixture is off while this runs, and comes back however it ends.
B=/run/current-system/sw/bin
exec 9>/run/airslice-sessions.lock
$B/flock -n 9 || { echo "another recording is running"; exit 1; }
trap "$B/systemctl start airslice-test-beacon" EXIT
trap "exit 1" HUP INT TERM
$B/systemctl stop airslice-test-beacon; $B/hciconfig hci0 down
$B/python3 launch.py record.py real "$@"

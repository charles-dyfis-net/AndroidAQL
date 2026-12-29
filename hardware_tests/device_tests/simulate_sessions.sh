# Record sessions on the simulator, over a virtual link (about 90 s for all, no radio):
#   sh simulate_sessions.sh FOLDER SESSION...|all
# Needs Python with bumble. The secrets are made up.
echo '{"token":"000102030405060708090a0b0c0d0e0f","wifi":["Test Net","not-a-real-password"]}' |
  PYTHONPATH="$(dirname "$0")/../fixture" python3 -m airslice_beacon.sessions virtual "$@"

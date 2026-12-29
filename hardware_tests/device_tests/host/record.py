"""Run the deployed copy of airslice_beacon.sessions, rather than the installed fixture's."""
import os, runpy, sys
for name in [m for m in sys.modules if m.startswith("airslice_beacon")]:
    del sys.modules[name]
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
runpy.run_module("airslice_beacon.sessions", run_name="__main__", alter_sys=True)

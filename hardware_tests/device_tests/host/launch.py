"""Run a script with the installed airslice-beacon's Python packages: python3 launch.py script args..."""
import os, re, runpy, shutil, sys
bin_dir = os.path.dirname(os.path.realpath(shutil.which("airslice-beacon")))
text = open(os.path.join(bin_dir, ".airslice-beacon-wrapped")).read()
python = text.split("\n", 1)[0][2:].strip()
if os.path.realpath(sys.executable) != os.path.realpath(python) and not os.environ.get("RELAUNCHED"):
    os.environ["RELAUNCHED"] = "1"
    os.execv(python, [python, *sys.argv])
import site
for path in re.findall(r"'(/nix/store/[^']+/site-packages)'", text):
    site.addsitedir(path)
sys.argv = sys.argv[1:]
sys.path.insert(0, os.path.dirname(os.path.abspath(sys.argv[0])))
runpy.run_path(sys.argv[0], run_name="__main__")

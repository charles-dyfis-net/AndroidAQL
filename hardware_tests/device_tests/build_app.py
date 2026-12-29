"""Build the test app: python3 build_app.py [CHECKOUT] sim|real [--install]

CHECKOUT is another copy of this repository, for testing a given commit. Works on a copy, never the checkout. The app gets its own ID, so the installed AirSlice and its data
are untouched. "sim" hears only the private simulator; "real" hears only real monitors.
"""
import os, pathlib, re, shutil, subprocess, sys, tempfile
import rig

ROOT = pathlib.Path(__file__).resolve().parents[2]
IDS = (("A050", "A060"), ("A051", "A061"), ("A095", "A065"), ("AirSlice TestMonitor", "TokenRig"))


def edit(path, change):
    before = path.read_text()
    after = change(before)
    if after == before:
        sys.exit(f"nothing to change in {path}; has the app's source moved?")
    path.write_text(after)


def main(checkout, target, install=False):
    if target not in ("sim", "real"):
        sys.exit(__doc__)
    copy = pathlib.Path(tempfile.gettempdir()) / "androidaql-device-test"
    files = subprocess.run(["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"], cwd=checkout, capture_output=True, check=True).stdout
    copy.mkdir(exist_ok=True)
    for stale in ("app/src", "hardware_tests"):      # the build cache stays
        shutil.rmtree(copy / stale, ignore_errors=True)
    for name in filter(None, files.decode().split("\0")):
        source = pathlib.Path(checkout, name)
        if source.is_file() and not name.startswith("hardware_tests/"):
            (copy / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, copy / name)

    def identifiers(text):
        lines = text.split("\n")
        for i, line in enumerate(lines):
            if "const val TEST_" in line:
                for old, new in IDS:
                    line = line.replace(old, new).replace(old.lower(), new.lower())
                lines[i] = line
        return "\n".join(lines)
    edit(copy / "app/src/main/java/io/github/androidaql/ble/QingpingBleParser.kt", identifiers)

    def gradle(text):
        text = text.replace('applicationId = "net.dyfis.androidaql"', f'applicationId = "{rig.PACKAGE}"', 1)
        start = text.index("        debug {")
        end = text.index("        release {", start)
        debug = text[start:end]
        for flag, value in (("REAL_BLE_BEACONS", target == "real"), ("TEST_BLE_BEACONS", target == "sim")):
            debug, count = re.subn(rf'({flag}", ")\w+', rf"\g<1>{str(value).lower()}", debug)
            if count != 1:
                sys.exit(f"{flag} not found once in the debug build type")
        return text[:start] + debug + text[end:]
    edit(copy / "app/build.gradle.kts", gradle)

    subprocess.run(["./gradlew", "assembleDebug", "-q", "--console=plain"], cwd=copy, check=True)
    apk = copy / f"{target}.apk"
    shutil.copy2(copy / "app/build/outputs/apk/debug/app-debug.apk", apk)
    print(apk)
    if install:
        print(rig.adb("install", "-r", str(apk)).strip().splitlines()[-1])


if __name__ == "__main__":
    arguments = [a for a in sys.argv[1:] if a != "--install"]
    if len(arguments) not in (1, 2):
        sys.exit(__doc__)
    main(os.path.expanduser(arguments[0]) if len(arguments) == 2 else ROOT, arguments[-1], "--install" in sys.argv)

# Hardware tests

A test fixture that stands in for a Qingping CGDN1 air quality monitor on stock firmware 4.8.5, and tests
that run a development build on a phone against it. The fixture advertises, pairs, provisions and
"upgrades" over Bluetooth LE. It uses test service UUIDs, so only a test build of the app will see it.

- **To run the tests,** see `device_tests/README.md`.
- **To set up a test host,** read on. The supplied image is for a Raspberry Pi 400; another Linux machine
  with a suitable Bluetooth adapter can fill the same role (see "Test host" in `device_tests/README.md`).

None of this is part of the app or its Gradle build. **Run the `nix` commands below from the repository root,**
and never use `path:.` there as the flake: it copies ignored files too, including signing keys and
recordings, into the world-readable Nix store.

## You must supply an SSH public key

The test host is headless and reached only by SSH, so the image needs your public key. No key is kept in
this repository, and **every command that builds the system needs this option**:

    --override-input authorizedKeys path:/absolute/path/to/your_key.pub

Without it the build stops with "No SSH public key given".

- The file has `authorized_keys` format, one public key per line.
- `hardware_tests/nix/authorized_keys` is ignored by git, so it is a convenient place for yours:
  `--override-input authorizedKeys path:$PWD/hardware_tests/nix/authorized_keys`
- Anyone holding a matching private key can log in as `aql`, which has passwordless sudo.
- Never give a private key: the file is copied into the world-readable Nix store.

Do not record your key path with `nix flake lock` or commit a `flake.lock` that mentions it.

## Build and flash

This needs an `aarch64-linux` builder: run it on such a machine or VM, or from any computer, macOS
included, whose Nix is set up to use one as a remote builder.

    nix build .#packages.aarch64-linux.sdImage \
      --override-input authorizedKeys path:$PWD/hardware_tests/nix/authorized_keys

The image is `result/sd-image/*.img.zst`. Decompress it onto an SD card, replacing `/dev/XXX`
with the card's device. **This erases the device**, so check the name first.

    zstd -dc result/sd-image/*.img.zst | sudo dd of=/dev/XXX bs=4M

Connect the test host to wired Ethernet and boot it. It answers as `airslice-beacon` (try
`airslice-beacon.lan`); log in as `aql`.

## Update a running test host

From a checkout on the builder, or on a computer that uses it remotely, with SSH access to the test host:

    HOST=aql@airslice-beacon.lan
    SYSTEM=$(nix build .#nixosConfigurations.beacon.config.system.build.toplevel \
      --override-input authorizedKeys path:$PWD/hardware_tests/nix/authorized_keys \
      --no-link --print-out-paths)
    nix-store --export $(nix-store -qR $SYSTEM) | ssh $HOST 'sudo nix-store --import >/dev/null'
    ssh $HOST "sudo nix-env -p /nix/var/nix/profiles/system --set $SYSTEM &&
             sudo $SYSTEM/bin/switch-to-configuration switch"

This sends the whole system each time. The new key list replaces the old one, so check that yours
is in it before switching.

## Use

On the test host:

| Command | Effect |
| --- | --- |
| `airslice-beacon status` | Current mode, persona and connection |
| `airslice-beacon pairing` | As if the touch bar had been held for 7 seconds |
| `airslice-beacon configured` | Normal running mode |
| `airslice-beacon wifi ok\|fail` | Whether Wi-Fi setup succeeds |
| `airslice-beacon persona stock\|esphome` | Which firmware to imitate |
| `airslice-beacon --help` | Cadence, telemetry scenarios, replay, and recording a real unit |

A firmware upgrade request downloads the file over plain HTTP, from private network addresses
only, and checks it. Nothing is flashed. The stock image leaves the fixture as stock; any other
valid image switches it to ESPHome.

Logs are in `/var/log/airslice-beacon/`. The `.btsnoop` files hold raw Bluetooth traffic,
**including any Wi-Fi password a client sends**; do not share them.

## Control API for integration tests

The daemon serves HTTP on port 8737 to reset the fixture, arm failures and read what happened;
`integration_test_spec.md` describes it. Each request needs the token the test host created on first boot:

    TOKEN=$(ssh aql@airslice-beacon.lan cat /var/lib/airslice-beacon/token)
    curl -H "Authorization: Bearer $TOKEN" http://airslice-beacon.lan:8737/v1/info

It is plain HTTP, so use it only on a network you trust.

## Tests

The package build runs them. To run them alone, from `hardware_tests/fixture/`, inside `nix develop`:

    python -m unittest discover -s tests

## Further reading

- `integration_test_spec.md`: the planned release suite, and the control API
- `test_fixture_requirements.md`: the original requirements, partly superseded
- `../docs/hardware_observations.md`: how the real monitor behaves

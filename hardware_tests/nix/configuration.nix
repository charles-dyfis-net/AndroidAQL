{ authorizedKeys, config, lib, pkgs, ... }:
let
  beacon = pkgs.callPackage ./package.nix { };
  logs = "/var/log/airslice-beacon";
in
{
  nixpkgs.hostPlatform = "aarch64-linux";
  system.stateVersion = "26.11";

  # SSH is the only way into a headless Pi, so refuse to build an image nobody can log in to.
  assertions = [{
    assertion = lib.trim (builtins.readFile authorizedKeys) != "";
    message = ''
      No SSH public key given. Add to your nix command:
        --override-input authorizedKeys path:/absolute/path/to/your_key.pub
      See hardware_tests/README.md.
    '';
  }];

  # sd-image-aarch64.nix adds console=ttyAMA0 (meant for QEMU). On a Pi 400 that UART is wired
  # to the Bluetooth chip, and kernel messages sent there stop it answering. mkForce replaces the
  # whole list, so the other default parameters are repeated. ttyS1 is the header-pin UART.
  boot.kernelParams = lib.mkForce [
    "console=ttyS1,115200n8"
    "console=tty0"
    "root=fstab"
    "loglevel=${toString config.boot.consoleLogLevel}"
    "lsm=${lib.concatStringsSep "," config.security.lsm}"
  ];

  # Bumble drives hci0 directly, so bluetoothd must not run.
  hardware.bluetooth.enable = false;
  # Carries brcm/BCM4345C5.hcd, the Pi 400 Bluetooth patch file.
  hardware.firmware = [ pkgs.raspberrypiWirelessFirmware ];
  hardware.enableRedistributableFirmware = true;

  networking.hostName = "airslice-beacon";
  services.avahi = {
    enable = true;
    nssmdns4 = true;
    settings.publish = {
      disable-publishing = false;
      publish-addresses = true;
    };
  };

  services.openssh = {
    enable = true;
    settings = {
      PasswordAuthentication = false;
      KbdInteractiveAuthentication = false;
      PermitRootLogin = "no";
    };
  };

  users.users.aql = {
    isNormalUser = true;
    extraGroups = [ "wheel" ];
    openssh.authorizedKeys.keyFiles = [ authorizedKeys ];
  };
  security.sudo.wheelNeedsPassword = false;
  # Allows `nixos-rebuild --target-host aql@airslice-beacon.local`.
  nix.settings.trusted-users = [ "root" "@wheel" ];
  nix.settings.experimental-features = [ "nix-command" "flakes" ];

  environment.systemPackages = [
    beacon
    (pkgs.python3.withPackages (ps: [ ps.bumble ]))
    pkgs.bluez # btmon, btmgmt, hciconfig
    pkgs.tmux
  ];

  # The integration-test control API; it requires the token in /var/lib/airslice-beacon/token.
  networking.firewall.allowedTCPPorts = [ 8737 ];

  systemd.services.airslice-test-beacon = {
    description = "CGDN1 test fixture";
    wantedBy = [ "multi-user.target" ];
    wants = [ "sys-subsystem-bluetooth-devices-hci0.device" ];
    after = [ "sys-subsystem-bluetooth-devices-hci0.device" ];
    startLimitIntervalSec = 0;
    serviceConfig = {
      # Bumble needs exclusive use of a controller that is down.
      ExecStartPre = "-${pkgs.bluez}/bin/hciconfig hci0 down";
      ExecStart = "${beacon}/bin/airslice-beacon daemon";
      Restart = "always";
      RestartSec = 5;
      # Lets wheel users use the control socket.
      Group = "wheel";
      RuntimeDirectory = "airslice-beacon";
      RuntimeDirectoryMode = "0750";
      StateDirectory = "airslice-beacon";
      LogsDirectory = "airslice-beacon";
    };
  };

  # HCI traffic between host and controller, one file per day. This is not an over-air capture.
  systemd.services.airslice-btmon = {
    wantedBy = [ "multi-user.target" ];
    before = [ "airslice-test-beacon.service" ];
    serviceConfig = {
      ExecStart = pkgs.writeShellScript "airslice-btmon" ''
        exec ${pkgs.bluez}/bin/btmon -w ${logs}/hci-$(${pkgs.coreutils}/bin/date +%Y%m%dT%H%M%S).btsnoop >/dev/null
      '';
      Restart = "always";
      RuntimeMaxSec = "1d";
      LogsDirectory = "airslice-beacon";
    };
  };
  systemd.tmpfiles.rules = [ "e ${logs} - - - 30d" ];

  services.journald.settings.Journal.Storage = "persistent";
  documentation.enable = false;
  boot.supportedFilesystems.zfs = lib.mkForce false;
}

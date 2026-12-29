{
  description = "AirSlice development, screenshot and Fastlane toolchain, and the hardware test host";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-26.11";

    # SSH public keys allowed to log in to the test host. The default is empty, which fails its build:
    # pass your own with --override-input (see hardware_tests/README.md).
    authorizedKeys = {
      url = "path:./hardware_tests/nix/no_keys";
      flake = false;
    };
  };

  outputs = { self, nixpkgs, authorizedKeys }:
    let
      systems = [
        "aarch64-darwin"
        "x86_64-linux"
        "aarch64-linux"
      ];
      forAllSystems = nixpkgs.lib.genAttrs systems;
    in
    {
      nixosConfigurations.beacon = nixpkgs.lib.nixosSystem {
        specialArgs = { inherit authorizedKeys; };
        modules = [
          "${nixpkgs}/nixos/modules/installer/sd-card/sd-image-aarch64.nix"
          ./hardware_tests/nix/configuration.nix
        ];
      };

      packages.aarch64-linux = {
        sdImage = self.nixosConfigurations.beacon.config.system.build.sdImage;
        airslice-beacon = self.nixosConfigurations.beacon.pkgs.callPackage ./hardware_tests/nix/package.nix { };
      };

      devShells = forAllSystems (system:
        let
          pkgs = import nixpkgs { inherit system; };
          python = pkgs.python3.withPackages (ps: [ ps.bumble ps.pillow ]); # bumble: hardware_tests/
        in
        {
          default = pkgs.mkShell {
            name = "airslice-dev";

            packages = [
              python
              pkgs.dejavu_fonts
              pkgs.fastlane
              pkgs.ffmpeg
              pkgs.gnused
              pkgs.oxipng
              pkgs.pngquant
              pkgs.resvg
              pkgs.uv
            ];

            shellHook = ''
              PS1="[airslice-shell] $PS1"
              export AIRSLICE_FONT_DIR="${pkgs.dejavu_fonts}/share/fonts/truetype"
              if [ -z "''${ANDROID_HOME:-}" ]; then
                if [ -d "$HOME/Library/Android/sdk" ]; then
                  export ANDROID_HOME="$HOME/Library/Android/sdk"
                elif [ -d "$HOME/Android/Sdk" ]; then
                  export ANDROID_HOME="$HOME/Android/Sdk"
                fi
              fi
            '';
          };
        });
    };
}

{
  description = "Raspberry Pi 400 CGDN1 test fixture for AirSlice";

  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-26.11";

  # SSH public keys allowed to log in to the Pi. The default is empty, which fails the build:
  # pass your own with --override-input (see README.md).
  inputs.authorizedKeys = {
    url = "path:./nix/no_keys";
    flake = false;
  };

  outputs = { self, nixpkgs, authorizedKeys }: {
    nixosConfigurations.beacon = nixpkgs.lib.nixosSystem {
      specialArgs = { inherit authorizedKeys; };
      modules = [
        "${nixpkgs}/nixos/modules/installer/sd-card/sd-image-aarch64.nix"
        ./nix/configuration.nix
      ];
    };

    packages.aarch64-linux = rec {
      sdImage = self.nixosConfigurations.beacon.config.system.build.sdImage;
      airslice-beacon = self.nixosConfigurations.beacon.pkgs.callPackage ./nix/package.nix { };
      default = sdImage;
    };

    # For device_tests/ and the fixture's unit tests, on the developer's computer.
    devShells = nixpkgs.lib.genAttrs [ "aarch64-darwin" "x86_64-darwin" "aarch64-linux" "x86_64-linux" ] (system:
      let pkgs = nixpkgs.legacyPackages.${system}; in {
        default = pkgs.mkShell {
          name = "airslice-beacon-dev";
          packages = [
            pkgs.gnused # macOS sed differs in -i and in regular expressions
            (pkgs.python3.withPackages (ps: [ ps.bumble ]))
          ];
        };
      });
  };
}

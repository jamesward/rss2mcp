{
  description = "rss2mcp";

  inputs = {
    blood-nix.url = "git+https://github.com/grisetio/blood-nix?ref=refs/tags/v0.10.0&shallow=1";
    nixpkgs.follows = "blood-nix/nixpkgs";
  };

  outputs = { self, blood-nix, nixpkgs }:
    let
      systems = [ "x86_64-linux" "aarch64-linux" "aarch64-darwin" ];
      forAllSystems = f: nixpkgs.lib.genAttrs systems (system: f system);
    in {
      packages = forAllSystems (system: {
        default = blood-nix.lib.${system}.buildBloodPackage {
          pname = "rss";
          version = "0.1.0";
          src = ./.;
          entry = "rss.main";
        };
      });

      devShells = forAllSystems (system: {
        default = blood-nix.lib.${system}.mkDevShell {
          src = ./.;
        };
      });
    };
}

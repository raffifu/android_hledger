# Overlay: hledger 2.0 from Hackage on top of nixpkgs' Haskell package set.
# nixpkgs (2026-12-17) still ships 1.52.4, so we pin 2.0 here.
final: prev:
let
  hl = final.haskell.lib.compose;
in
{
  haskellPackages = prev.haskellPackages.override (old: {
    overrides = final.lib.composeExtensions (old.overrides or (_: _: { })) (
      hfinal: hprev: {
        hledger-lib = hl.dontCheck (
          hfinal.callHackageDirect {
            pkg = "hledger-lib";
            ver = "2.0";
            sha256 = "sha256-FNST89BqijvQuRqLvSwVGTes+xYff1W53wgEW6ggBzw=";
          } { }
        );
        hledger = hl.dontCheck (
          hl.dontHaddock (
            hfinal.callHackageDirect {
              pkg = "hledger";
              ver = "2.0";
              sha256 = "sha256-CM6xn4zI5l4pTN+A9vqhEe1X+QIUeqRhbhYlEF95/0k=";
            } { }
          )
        );
      }
    );
  });
}

# rustledger's `rledger` CLI, pinned to one release: upstream's prebuilt static musl binary for the
# given target, checked against the release's published SHA-256. nixpkgs (2026-12-17) doesn't package
# rustledger, and building it for aarch64 from source needs a cross rustc that isn't in the binary cache.
# shortcut: trusts upstream's release build; build from source (rustPlatform) once a cached cross rustc exists.
{ runCommand, fetchurl, target }:
let
  version = "0.25.0";
  # From the release's rustledger-v0.25.0-<target>.tar.gz.sha256 files.
  sha256 = {
    x86_64-unknown-linux-musl = "d384c60a1718fcae84b57eb8cbf7140f19076e67e37e3c5bc902d935e551ade5";
    aarch64-unknown-linux-musl = "f1f026f857ad46852098e0f6eaa46d2ed88fc23938ba07095d2b137d22866ba8";
  }.${target};
  tarball = fetchurl {
    url = "https://github.com/rustledger/rustledger/releases/download/v${version}/rustledger-v${version}-${target}.tar.gz";
    inherit sha256;
  };
in
runCommand "rustledger-${version}-${target}" { inherit version; meta.mainProgram = "rledger"; } ''
  mkdir -p $out/bin
  tar -xzf ${tarball} -C $TMPDIR
  install -m 755 "$(find $TMPDIR -type f -name rledger | head -n1)" $out/bin/rledger
''

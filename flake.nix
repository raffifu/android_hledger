{
  description = "Ledger: an Android app that runs hledger 2.0 on the phone";

  # nixpkgs-unstable of 2026-12-17 (rev 1e69be93f906), the same snapshot the app was built and tested with.
  inputs.nixpkgs.url = "https://releases.nixos.org/nixpkgs/nixpkgs-27.05pre1144026.1e69be93f906/nixexprs.tar.zst";

  outputs =
    { self, nixpkgs }:
    let
      # Google ships the Android build tools for x86_64 Linux, so that's where the APK is built.
      system = "x86_64-linux";
      hledger2 = import ./nix/hledger-2.nix;

      pkgs = import nixpkgs {
        inherit system;
        overlays = [ hledger2 ];
        config = {
          # The Android SDK is unfree. Building with this flake accepts the Android SDK license,
          # as Android Studio's setup would ask you to.
          allowUnfree = true;
          android_sdk.accept_license = true;
        };
      };

      hl = pkgs.haskell.lib.compose;

      # hledger 2.0 for this computer: the test oracle for the app's core.
      hledger = hl.justStaticExecutables pkgs.haskellPackages.hledger;

      # hledger 2.0 for the phone: aarch64, statically linked against musl, so it needs nothing from
      # Android. GHC is cross-compiled from source the first time (about an hour or two, then cached).
      cross = pkgs.pkgsCross.aarch64-multiplatform-musl.pkgsStatic;
      hledgerAarch64 = hl.justStaticExecutables cross.haskellPackages.hledger;

      # The same, as one file with its checksum, ready for the APK.
      hledgerAndroid = pkgs.runCommand "hledger-android-arm64" { } ''
        mkdir -p $out
        cp ${hledgerAarch64}/bin/hledger $out/libhledger.so
        chmod 755 $out/libhledger.so
        sha256sum $out/libhledger.so | cut -d' ' -f1 > $out/libhledger.so.sha256
      '';

      # Keep these in line with android/app/build.gradle.kts (compileSdk) and AGP 8.12's build tools.
      platformVersion = "36";
      buildToolsVersion = "35.0.0";
      android = pkgs.androidenv.composeAndroidPackages {
        platformVersions = [ platformVersion ];
        buildToolsVersions = [ buildToolsVersion ];
        includeEmulator = false;
        includeSystemImages = false;
        includeNDK = false;
        includeSources = false;
      };
      androidHome = "${android.androidsdk}/libexec/android-sdk";
      jdk = pkgs.jdk17;
      env = {
        ANDROID_HOME = androidHome;
        ANDROID_SDK_ROOT = androidHome;
        JAVA_HOME = jdk.home;
        # Gradle downloads its own aapt2, which can't run on NixOS. Use the Nix SDK's.
        GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${androidHome}/build-tools/${buildToolsVersion}/aapt2";
        HLEDGER_TEST_BINARY = "${hledger}/bin/hledger";
      };

      findRoot = ''
        root="$(git rev-parse --show-toplevel 2>/dev/null || pwd)"
        if [ ! -x "$root/android/gradlew" ]; then
          echo "Run this from inside the hledger-android-app checkout." >&2
          exit 1
        fi
      '';

      apkScript = pkgs.writeShellApplication {
        name = "build-apk";
        runtimeInputs = [ jdk pkgs.git pkgs.coreutils ];
        text = ''
          export ANDROID_HOME=${env.ANDROID_HOME}
          export ANDROID_SDK_ROOT=${env.ANDROID_SDK_ROOT}
          export JAVA_HOME=${env.JAVA_HOME}
          export GRADLE_OPTS="${env.GRADLE_OPTS}"
          ${findRoot}
          # Set HLEDGER_ANDROID_BINARY to use an arm64 hledger you built elsewhere.
          bin="''${HLEDGER_ANDROID_BINARY:-${hledgerAndroid}/libhledger.so}"
          sha="$(sha256sum "$bin" | cut -d' ' -f1)"
          cd "$root/android"
          ./gradlew assembleRelease -Phledger.binary="$bin" -Phledger.sha256="$sha" "$@"
          echo
          echo "APK: $root/android/app/build/outputs/apk/release/app-release.apk"
        '';
      };

      testScript = pkgs.writeShellApplication {
        name = "test-core";
        runtimeInputs = [ jdk pkgs.git ];
        text = ''
          export JAVA_HOME=${env.JAVA_HOME}
          ${findRoot}
          cd "$root/android"
          ./gradlew -PcoreOnly=true :core:test -Phledger.test.binary=${hledger}/bin/hledger "$@"
        '';
      };

      app = drv: desc: {
        type = "app";
        program = "${drv}/bin/${drv.name}";
        meta.description = desc;
      };
    in
    {
      packages.${system} = {
        inherit hledger hledgerAarch64 hledgerAndroid;
        default = hledgerAndroid;
      };

      apps.${system} = {
        # nix run .#apk builds the debug APK, with hledger for arm64 inside it.
        apk = app apkScript "Build the debug APK";
        # nix run .#test runs the core's tests against real hledger 2.0.
        test = app testScript "Run the core tests against hledger 2.0";
        default = app apkScript "Build the debug APK";
      };

      devShells.${system}.default = pkgs.mkShell (
        env
        // {
          packages = [ android.androidsdk jdk pkgs.git hledger ];
          shellHook = ''
            echo "Android SDK ${platformVersion}, JDK 17 and hledger 2.0 ready."
            echo "Tests: cd android && ./gradlew -PcoreOnly=true :core:test"
            echo "APK:   nix run .#apk"
          '';
        }
      );
    };
}

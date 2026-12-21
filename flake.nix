{
  description = "Ledger: an Android app that runs rustledger (beancount) on the phone";

  # nixpkgs-unstable of 2026-12-17 (rev 1e69be93f906), the same snapshot the app was built and tested with.
  inputs.nixpkgs.url = "https://releases.nixos.org/nixpkgs/nixpkgs-27.05pre1144026.1e69be93f906/nixexprs.tar.zst";

  outputs =
    { self, nixpkgs }:
    let
      # Google ships the Android build tools for x86_64 Linux, so that's where the APK is built.
      system = "x86_64-linux";
      pkgs = import nixpkgs {
        inherit system;
        config = {
          # The Android SDK is unfree. Building with this flake accepts the Android SDK license,
          # as Android Studio's setup would ask you to.
          allowUnfree = true;
          android_sdk.accept_license = true;
        };
      };

      # rustledger for this computer: the test oracle for the app's core.
      rustledger = pkgs.callPackage ./nix/rustledger.nix { target = "x86_64-unknown-linux-musl"; };

      # rustledger for the phone: aarch64, statically linked against musl, so it needs nothing from Android.
      rustledgerAarch64 = pkgs.callPackage ./nix/rustledger.nix { target = "aarch64-unknown-linux-musl"; };

      # The same, as one file with its checksum, ready for the APK.
      rustledgerAndroid = pkgs.runCommand "rustledger-android-arm64" { } ''
        mkdir -p $out
        cp ${rustledgerAarch64}/bin/rledger $out/librledger.so
        chmod 755 $out/librledger.so
        sha256sum $out/librledger.so | cut -d' ' -f1 > $out/librledger.so.sha256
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
        RLEDGER_TEST_BINARY = "${rustledger}/bin/rledger";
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
          # Set RLEDGER_ANDROID_BINARY to use an arm64 rledger you built elsewhere.
          bin="''${RLEDGER_ANDROID_BINARY:-${rustledgerAndroid}/librledger.so}"
          sha="$(sha256sum "$bin" | cut -d' ' -f1)"
          cd "$root/android"
          ./gradlew assembleDebug -Prledger.binary="$bin" -Prledger.sha256="$sha" "$@"
          echo
          echo "APK: $root/android/app/build/outputs/apk/debug/app-debug.apk"
        '';
      };

      testScript = pkgs.writeShellApplication {
        name = "test-core";
        runtimeInputs = [ jdk pkgs.git ];
        text = ''
          export JAVA_HOME=${env.JAVA_HOME}
          ${findRoot}
          cd "$root/android"
          ./gradlew -PcoreOnly=true :core:test -Prledger.test.binary=${rustledger}/bin/rledger "$@"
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
        inherit rustledger rustledgerAarch64 rustledgerAndroid;
        default = rustledgerAndroid;
      };

      apps.${system} = {
        # nix run .#apk builds the debug APK, with rledger for arm64 inside it.
        apk = app apkScript "Build the debug APK";
        # nix run .#test runs the core's tests against the real rledger.
        test = app testScript "Run the core tests against rustledger";
        default = app apkScript "Build the debug APK";
      };

      devShells.${system}.default = pkgs.mkShell (
        env
        // {
          packages = [ android.androidsdk jdk pkgs.git rustledger ];
          shellHook = ''
            echo "Android SDK ${platformVersion}, JDK 17 and rustledger ${rustledger.version} ready."
            echo "Tests: cd android && ./gradlew -PcoreOnly=true :core:test"
            echo "APK:   nix run .#apk"
          '';
        }
      );
    };
}

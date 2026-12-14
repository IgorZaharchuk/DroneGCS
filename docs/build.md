# Android build

DroneGCS is built on GitHub-hosted runners with GitHub Actions. A local Android Studio installation is not required for CI builds.

## CI configuration

Workflow: [Android CI](../.github/workflows/android.yml)

The workflow runs on:
- pushes to `main`;
- pull requests;
- manual dispatch from the GitHub Actions page.

Pinned build environment:
- JDK 17 (Eclipse Temurin);
- Gradle 9.6.0;
- Android Gradle Plugin 9.5.0;
- Kotlin 2.4.10;
- Android SDK platform 36;
- application `minSdk 29`, `targetSdk 35`.

## Downloading the APK

Open the repository's **Actions** tab, select a successful **Android CI** run, and download the `DroneGCS-debug` artifact.

The debug APK is for development and device testing. A separately configured release signing workflow will be added before release distribution.

## UVC dependency

The initial app declares AUSBC 3.6.0 from JitPack:

`com.github.ernestp.AndroidUSBCamera:libausbc:3.6.0`

The first CI build also verifies that this dependency can be resolved. USB enumeration is implemented in the initial diagnostics screen; camera opening and frame callbacks are the next milestone.

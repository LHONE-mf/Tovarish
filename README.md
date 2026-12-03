# Tovarish

Local Android AI chat for OnePlus 15 (Snapdragon 8 Elite Gen 5 / SM8850, 12 GB RAM).

## Development candidate

The `android/` project tracks the Android source produced by the pinned
[Qualcomm GenieX sample](https://github.com/qualcomm/ai-hub-apps/tree/e6477cfa238acaffe01ed45de4cfcbd53abbc99d/geniex_chat_android)
and the Tovarish development changes. See `android/UPSTREAM_COMMIT` and
`android/QUALCOMM-LICENSE.txt`. The app uses the pinned GenieX SDK
`com.qualcomm.qti:geniex-android:0.3.5` from Maven Central.

With JDK 17, Gradle 8.13, Android API 34, Build Tools 34.0.0, and NDK
27.3.13750724, run from `android/`:

```sh
gradle --no-daemon testDebugUnitTest assembleDebug
```

The existing Build Tovarish APK workflow verifies the development certificate,
package and launcher label. For a manually requested test APK, dispatch the
workflow with `upload_apk` enabled. Keep the existing app installed when
upgrading a compatible signed development build.

See the [architecture audit](docs/ARCHITECTURE_AUDIT.md) for reproduction,
integration tests and OnePlus 15 acceptance.

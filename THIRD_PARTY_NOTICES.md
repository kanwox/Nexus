# Third-Party Notices

Nexus is distributed under the GNU General Public License v3.0 (see [LICENSE](LICENSE))
because it links against the GPL-licensed Mihomo core. The components below keep their own
licenses; this file satisfies the attribution requirements for binary distribution.

## Bundled native components & rule databases

| Component | Version / provenance | Upstream source | License |
| :--- | :--- | :--- | :--- |
| Mihomo (Clash.Meta) core — `app/src/main/jniLibs/arm64-v8a/libclash.so` | `ClashMetaForAndroid` `2.11.36` (built with Go `1.27.1`, 16 KB ELF-aligned `arm64-v8a`) | <https://github.com/MetaCubeX/mihomo> / <https://github.com/MetaCubeX/ClashMetaForAndroid> | GPL-3.0 |
| Mihomo Android bridge — `app/src/main/jniLibs/arm64-v8a/libbridge.so`, `com.github.kr328.clash.core.*` | Derived from ClashForAndroid JNI bridge (16 KB ELF-aligned `arm64-v8a`) | <https://github.com/Kr328/ClashForAndroid> | GPL-3.0 |
| MetaCubeX GeoIP database — `app/src/main/assets/geoip.metadb` | MaxMind `build_epoch` `0x6AA1FAA7` (`2026-09-10 00:32:39 UTC`) | <https://github.com/MetaCubeX/meta-rules-dat> | GPL-3.0 |
| MetaCubeX GeoSite database — `app/src/main/assets/geosite.dat` | Bundled release snapshot synced with `geoip.metadb` | <https://github.com/MetaCubeX/meta-rules-dat> | GPL-3.0 |

The corresponding source for the GPL components is available at the upstream projects
above. If you redistribute this application, you must also comply with GPL-3.0 (provide the
license text, keep the notices, and make the corresponding source available).

## Third-party libraries

Versions are centrally managed in [`gradle/libs.versions.toml`](gradle/libs.versions.toml) and
verified via SHA-256 checksums in [`gradle/verification-metadata.xml`](gradle/verification-metadata.xml).

| Library | Version | License |
| :--- | :--- | :--- |
| AndroidX Core (`androidx.core:core`) | `1.19.1` | Apache-2.0 |
| AndroidX Lifecycle (`lifecycle-runtime-ktx`, `lifecycle-runtime-compose`, `lifecycle-viewmodel-compose`) | `2.11.1` | Apache-2.0 |
| AndroidX Activity Compose (`activity-compose`) | `1.13.0` | Apache-2.0 |
| Jetpack Compose BOM (`androidx.compose:compose-bom`, UI / Material3 / Material Icons) | `2026.09.00` | Apache-2.0 |
| AndroidX WorkManager (`work-runtime-ktx`, transitively bundling AndroidX Room & SQLite) | `2.12.0` | Apache-2.0 |
| AndroidX Profile Installer (`androidx.profileinstaller:profileinstaller`) | `1.4.1` | Apache-2.0 |
| AndroidX CameraX (`camera-camera2`, `camera-lifecycle`, `camera-compose`, `camera-view`) | `1.7.0` | Apache-2.0 |
| Kotlin standard library & compiler plugins | `2.4.21` | Apache-2.0 |
| `kotlinx-coroutines-android` / `kotlinx-coroutines-test` (test only) | `1.11.0` | Apache-2.0 |
| `kotlinx-serialization-json` | `1.13.0` | Apache-2.0 |
| OkHttp (`com.squareup.okhttp3:okhttp`) / Okio (transitive) | `5.5.1` | Apache-2.0 |
| SnakeYAML (`org.yaml:snakeyaml`) | `2.7` | Apache-2.0 |
| ZXing (`com.google.zxing:core`) | `3.5.4` | Apache-2.0 |
| quickjs-kt (`io.github.dokar3:quickjs-kt-android`, JVM test variant `quickjs-kt-jvm`) / QuickJS | `1.0.18` | MIT |
| JUnit 4 (test only) | `4.13.2` | EPL-1.0 |
| AndroidX Test (`ext:junit`, `runner`, `core`, androidTest only) | `1.3.0` / `1.7.0` / `1.7.0` | Apache-2.0 |

## Fonts

The optional "SF Pro / PingFang SC" UI font setting references fonts that may be installed on
the device (`DeviceFontFamilyName`). No Apple font files are bundled with this application;
when the fonts are absent the system default is used.

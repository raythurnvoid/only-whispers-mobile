# Third-party notices

The [MIT licence](LICENSE) covers this project's code and its own artwork,
including the Android vectors and the Only Whispers marble textures and marks.
Third-party work keeps its original terms.

## Android app

The APK includes [NOTICE.txt](app/src/main/assets/NOTICE.txt) in its assets.
It lists versions, licence texts, native dependency notices and source links
for the unmodified Mozilla Public License 2.0 components.

- [iroh Android](https://github.com/n0-computer/iroh-ffi/tree/v2.0.0) and
  [JNA](https://github.com/java-native-access/jna/blob/5.17.0/LICENSE) use the Apache 2.0 option.
  JNA includes [libffi](https://github.com/libffi/libffi/blob/v3.4.7/LICENSE).
- [Kotlin](https://github.com/JetBrains/kotlin), [coroutines](https://github.com/Kotlin/kotlinx.coroutines),
  [annotations](https://github.com/JetBrains/java-annotations), [AndroidX](https://android.googlesource.com/platform/frameworks/support/),
  [Guava](https://github.com/google/guava), [ZXing](https://github.com/zxing/zxing)
  and [ZXing Android Embedded](https://github.com/journeyapps/zxing-android-embedded) use Apache 2.0.
- [TinyASR](https://github.com/dkaraush/tinyasr/tree/c2e03f26442ab2e4b9e14c3919a85eede2f86d84)
  writes text on the phone. The APK has its arm64 library, unmodified, under Apache 2.0.
  `scripts/build-tinyasr.sh` builds it. The app downloads its [models](https://huggingface.co/TelegramMessenger/TinyASR/tree/0b8ad96c026b90e3d47e20fa2b3d7b0c87a68239)
  (Apache 2.0) only when the user asks. One of them is [Silero VAD](https://github.com/snakers4/silero-vad) (MIT).
  Do not publish an x86-64 build of the library. It has code from authors who
  [did not confirm the change to Apache 2.0](https://github.com/dkaraush/tinyasr/issues/143). The arm64 build has none of it.
- [Cinzel](app/src/main/res/raw/cinzel_license.txt) and
  [EB Garamond](app/src/main/res/raw/ebgaramond_license.txt) use SIL Open Font License 1.1.
  Both notices ship in the app.

## Tests and tools

- The made-up sentence in `app/src/madeUpSound/resources` was generated with
  [Flite](https://github.com/festvox/flite/blob/6c9f20dc915b17f5619340069889db0aa007fcdc/COPYING)
  and its [CMU US SLT voice](https://github.com/festvox/flite/blob/6c9f20dc915b17f5619340069889db0aa007fcdc/lang/cmu_us_slt/cmu_us_slt.c).
  It is 16 kHz mono 16-bit PCM. The APK has the same sound as `res/raw/speed_test.pcm`, to measure the speed of the phone.
  [Carnegie Mellon University terms](TEST-SOUND-LICENSE.txt) apply to the voice and software.
- The [Gradle wrapper](https://gradle.org/release-checksums/) uses Apache 2.0.
  It includes software developed by the Apache Software Foundation.
  Android build tools and AndroidX Test use Apache 2.0.
  [JUnit 4](https://github.com/junit-team/junit4) uses EPL 1.0.
  [Robolectric](https://github.com/robolectric/robolectric) uses MIT.
- The relay includes [iroh-relay](https://github.com/thibmeu/iroh-relay/tree/3a69a7a2)
  code by Thibault Meunier under [MIT](relay/LICENSE-iroh-relay).
  Its package references include @noble/hashes, quicvarint, Vitest and
  @cloudflare/vitest-pool-workers (MIT), Wrangler and @cloudflare/workers-types
  (MIT or Apache 2.0) and TypeScript (Apache 2.0).
- The laptop test references @number0/iroh (MIT or Apache 2.0),
  qrcode and Electron (MIT). The relay and laptop test packages are installed
  separately and are absent from the APK.

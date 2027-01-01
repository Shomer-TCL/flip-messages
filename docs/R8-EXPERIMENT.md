# Messages code optimization research (not a release)

Separate branch based exactly on published v0.2.3, commit
`07608910e38c637d87ddd602ae8c04578ec7b271`. Do not combine with generated
first-party profile, new dependency, resource shrinking, obfuscation, target
SDK bump or source optimizations before measuring each arm.

Build opt-in `./gradlew :app:assembleRelease -PSHOMER_R8_EXPERIMENT=true`.
Default builds unchanged. The first experiment retains names
(`-dontobfuscate`) and resources, but permits R8 shrinking and code optimization.
No broad -dontwarn, no app-wide keep. Review R8 warnings, mapping, seeds,
usage, configuration, permissions and manifest entry points. Preserve existing
library baseline profiles rewritten by AGP to the actual optimized DEX.
Do not publish an experiment.

Source audit:
- `util/MmsUserAgent.kt::applyToConfig` accesses the third-party static
  `com.android.mms.MmsConfig.mHttpParams` using getDeclaredField, catches
  exceptions. Without explicit keep, failure can be silent and carrier UA
  compatibility regress. Rule protects field only; synthetic carrier
  test should verify actual old engine config injection as well as new
  direct transport behavior.
- `data/Db.kt` uses `Room.databaseBuilder(... AppDb::class.java, "dsms.db")`;
  generated AppDb_Impl and Room consumer rules are kept. Verify original
  user data/schema migration, draft, messages/attachments, backup restoration,
  and all existing DB tests.
- `data/AutoReplyTicket.kt::configurationProof` hashes runtime class names
  of scalar SharedPreferences values (platform boxed types/String; sets
  explicitly canonicalized). No discovered custom class as persisted name.
  Still verify pending alarm/scheduled delivery across same-signature
  synthetic upgrade; never send to external recipient.
- Custom XML views, manifest activities/providers/receivers/services,
  signature permission, pending intent classes, bytecode-generated Room,
  library codecs, XML preferences and Kotlin metadata are compatibility
  boundaries. No direct first-party JNI entry points found.

QA plan: normal full 19 groups and release-equivalent 16 black-box
keypad groups, existing `tools/ci/android-e2e.sh` accepts experimental
`SHOMER_EXACT_RELEASE_APK` on disposable emulator only (rejects native,
incoming-mms and routes-media instrumentation-only groups rather than
pretending they pass). Sign unsigned APK with isolated disposable test key;
verify every non-signature ZIP member equals original unsigned payload.
Native tests invoke actual production package with no debug suffix.
Real carrier disabled: network/data off and synthetic emulator radio.
Prioritize incoming-stress, auto-reply, incoming route, notification
navigation, hide, whitelist/blacklist, backup, scheduled send, media
and exact old→new in-place data migration (both source APKs signed with
same temporary key, no production key in CI).

For instrumentation against actual optimized release, experimental
`-PSHOMER_R8_INSTRUMENT_RELEASE=true` changes testBuildType to release and
uses debug signing if no release key supplied. Test compilation/runtime
can reveal references to code removed by R8; no unresolved test references
may be dismissed as native success. Do not introduce production keep
rules solely to make debug-only tests compile: prefer observable tests
or a separate instrumentation-only fixture. If release instrumentation
alters packaged DEX, measure and test the production-equivalent payload
separately.

Compare signed baseline and optimized candidate with identical
library baseline compilation (both speed-profile with APK+DM, also
separate APK-only initial launch). Measure exact APK/DEX footprint,
initial display, thread/search readiness, own process PSS, and repeated
warm/cold opens. Emulator results directional, physical TCL acceptance
required. No ROM settings modified.

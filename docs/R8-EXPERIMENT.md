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

QA plan: full 19 groups, explicitly distinct payloads. 16 black-box keypad
groups run the exact optimized non-debuggable production release package
`com.shomer.messages`. Three instrumentation-only groups (native,
incoming-mms and routes-media) use a separately built optimized
`com.shomer.messages.debug` variant plus its matching test APK. Both
variants use the same R8 experiment settings and keep config; the debug
variant alone also preserves the existing fake carrier hook/interface.
No production hook or code change.

The previous release-target instrumentation build (run 53180350993)
compiled production R8 and passed debug unit tests, but release test
compilation rejected `IncomingCarrierHooks.installForInstrumentation`
because it deliberately exists only in the debug source set. Route and
incoming-MMS tests also assert the debug package. Keep that separation
rather than add hooks or relax assertions in production. Build production,
optimized debug, matching androidTest and host unit tests in one Gradle
invocation: `-PSHOMER_R8_EXPERIMENT=true -PSHOMER_R8_INSTRUMENT_DEBUG=true`.
The optional debug fixture rules never enter the production APK. The
workflow verifies both mapping reports, release package/permissions/debuggable
flag, debug package, test target, signing and exact ZIP member equality
before matrix execution. It also verifies that fake hook method name is
absent in release and retained in debug. R8 failures in either variant
are evidence, not a reason to silently skip a group.

Real carrier disabled: network/data off and synthetic emulator radio.
Prioritize incoming-stress, auto-reply, incoming route, notification
navigation, hide, whitelist/blacklist, backup, scheduled send, media
and exact old→new in-place data migration (both source APKs signed with
same temporary key, no production key in CI). Debug instrumentation
coverage is not proof that production fake-carrier injection exists
(it must not), nor is a passing debug-only test proof that optimized
production behaves identically.

Compare signed baseline and optimized candidate with identical
library baseline compilation (both speed-profile with APK+DM, also
separate APK-only initial launch). Measure exact APK/DEX footprint,
initial display, thread/search readiness, own process PSS, and repeated
warm/cold opens. Emulator results directional, physical TCL acceptance
required. No ROM settings modified.


## 0.2.4 production candidate (after measured result)
The 0.2.3 isolated R8 experiment (`f28c391429b1f51903681c3b52a47f8519a2b21b`)
passed all sixteen exact non-debuggable APK black-box Android groups.
The matched speed-profile APK+DM comparison (run 53184876038, 12 cold
runs per arm) measured list PSS 45,487.5→35,015 KiB, thread PSS
49,434.5→38,729 KiB and median initial display 326→307.5 ms.
These are emulator measurements, not physical TCL guarantees.
APK size fell 8,403,518→4,405,700 and DEX 15,885,676→4,283,708 bytes.
The final candidate remains profile-only-library as before; no first-party
profile, no obfuscation, no resource shrinking, no logic/permission changes.
Release R8 is now default; ordinary developer debug is unchanged.

Three external optimized-debug instrumentation groups previously failed on
separate-APK test-only ABI references. The debug-only fixture rules now
retain the audited externally referenced DEX ABI, not production code.
Derivation inputs were the verified artifact 18419376802 from run
53183193248 (archive SHA256
874e86a4caeaa67dafd28e7e4f630dc8ef1e6f4bbf1b6246f58abfa2ad90b880),
specifically androidTest.apk, old-original.apk and debug.apk.
Read DEX string/type/proto/method/field/class tables and actual class-data
declarations; exclude definitions belonging to the test APK itself.
For each referenced application/library type, member and field, retain
its symbolic owner and matching declaration obtained through ancestors.
Resolve internal Kotlin debug names against matching unoptimized release
names; retain test callback declarations on superclass/interfaces and
matching generated Room DAO and AppDb implementations. Keep exact
signatures and descriptor classes; do not issue app-wide or production
keep rules. This retains 182 external owners and 451 exact member signatures
(including duplicate inherited symbolic references). A symbolic declaration
may be inherited and need not exist directly in its named class.
The test-only carrier interfaces remain preserved. Optimized-debug
instrumentation is explicitly not a production performance measurement.

Run the branch-scoped exact-production workflow (theme-pictures.yml)
with no prior-run input to build and retain final unsigned production APK,
optimized debug APK and matching AndroidTest APK once. Audit release
version, manifest (only version fields may differ), permissions, exact
payload, optimizer reports and debug-hook isolation, then require all 19
native groups. No release unless every group passes. The regular Android
end-to-end workflow remains unchanged. User-facing Store notes should only
describe lighter/faster Messages and not include developer test details.

# Research lane: shrink and optimize, retain all names in initial experiment.
# Do not promote this flag to production without measured performance, exact
# release QA, a tested narrower compatibility strategy and owner review.
-dontobfuscate

# Directly proven reflection, app util/MmsUserAgent.kt::applyToConfig.
# Keep field name, storage and value writes, not the entire MMS engine.
-keepclassmembers class com.android.mms.MmsConfig {
    *** mHttpParams;
}

# Room locates the generated implementation reflectively. The AndroidX
# consumer rules already protect RoomDatabase subclasses; explicit narrow
# rule for the sole local schema anchors it for this experiment.
-keep class com.shomer.messages.data.AppDb_Impl {
    public <init>();
}

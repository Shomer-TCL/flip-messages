# Instrumentation-only boundary. The release source set has no mutable hook and never uses this file.
# Preserve the fake-carrier installation API and interface dispatch required by the separate debug test APK.
-keep class com.shomer.messages.sms.IncomingCarrierHooks { *; }
-keep interface com.shomer.messages.sms.IncomingMmsCarrier { *; }

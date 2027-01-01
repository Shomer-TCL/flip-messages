# Instrumentation-only boundary. The release source set has no mutable hook and never uses this file.
# Preserve the fake-carrier installation API and interface dispatch required by the separate debug test APK.
-keep class com.shomer.messages.sms.IncomingCarrierHooks { *; }
-keep interface com.shomer.messages.sms.IncomingMmsCarrier { *; }

# Debug-only external test ABI, derived from audited AndroidTest, original and optimized debug DEX.
# Referenced types, exact referenced members, inherited declarations, callback overrides, Room DAO implementations.
-keep,includedescriptorclasses class android.app.AppComponentFactory {
    android.app.Activity instantiateActivity(java.lang.ClassLoader,java.lang.String,android.content.Intent);
    android.app.Application instantiateApplication(java.lang.ClassLoader,java.lang.String);
}
-keep,includedescriptorclasses interface androidx.annotation.ChecksSdkIntAtLeast {
}
-keep,includedescriptorclasses interface androidx.annotation.NonNull {
}
-keep,includedescriptorclasses interface androidx.annotation.Nullable {
}
-keep,includedescriptorclasses interface androidx.annotation.RequiresApi {
}
-keep,includedescriptorclasses class androidx.annotation.RestrictTo$Scope {
    androidx.annotation.RestrictTo$Scope LIBRARY;
    androidx.annotation.RestrictTo$Scope LIBRARY_GROUP;
}
-keep,includedescriptorclasses interface androidx.annotation.RestrictTo {
}
-keep,includedescriptorclasses interface androidx.annotation.VisibleForTesting {
}
-keep,includedescriptorclasses class androidx.recyclerview.widget.RecyclerView$Adapter {
    int getItemCount();
    long getItemId(int);
}
-keep,includedescriptorclasses class androidx.recyclerview.widget.RecyclerView$ViewHolder {
    android.view.View itemView;
    int getBindingAdapterPosition();
    long getItemId();
}
-keep,includedescriptorclasses class androidx.recyclerview.widget.RecyclerView {
    androidx.recyclerview.widget.RecyclerView$Adapter getAdapter();
    androidx.recyclerview.widget.RecyclerView$ViewHolder findViewHolderForAdapterPosition(int);
    androidx.recyclerview.widget.RecyclerView$ViewHolder findViewHolderForItemId(long);
    androidx.recyclerview.widget.RecyclerView$ViewHolder getChildViewHolder(android.view.View);
    void scrollToPosition(int);
}
-keep,includedescriptorclasses class androidx.room.Room {
    androidx.room.RoomDatabase$Builder databaseBuilder(android.content.Context,java.lang.Class,java.lang.String);
    androidx.room.RoomDatabase$Builder inMemoryDatabaseBuilder(android.content.Context,java.lang.Class);
}
-keep,includedescriptorclasses class androidx.room.RoomDatabase$Builder {
    androidx.room.RoomDatabase build();
}
-keep,includedescriptorclasses class androidx.room.RoomDatabase {
    void close();
}
-keep,includedescriptorclasses class androidx.room.RoomDatabaseKt {
    java.lang.Object withTransaction(androidx.room.RoomDatabase,kotlin.jvm.functions.Function1,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class androidx.room.migration.Migration {
    void migrate(androidx.sqlite.db.SupportSQLiteDatabase);
}
-keep,includedescriptorclasses interface androidx.sqlite.db.SupportSQLiteDatabase {
    android.database.Cursor query(java.lang.String);
    void beginTransaction();
    void endTransaction();
    void execSQL(java.lang.String);
    void execSQL(java.lang.String,java.lang.Object[]);
    void setForeignKeyConstraintsEnabled(boolean);
    void setTransactionSuccessful();
}
-keep,includedescriptorclasses class androidx.sqlite.db.SupportSQLiteOpenHelper$Callback {
    <init>(int);
    void onConfigure(androidx.sqlite.db.SupportSQLiteDatabase);
    void onCreate(androidx.sqlite.db.SupportSQLiteDatabase);
    void onUpgrade(androidx.sqlite.db.SupportSQLiteDatabase,int,int);
}
-keep,includedescriptorclasses class androidx.sqlite.db.SupportSQLiteOpenHelper$Configuration$Builder {
    androidx.sqlite.db.SupportSQLiteOpenHelper$Configuration build();
    androidx.sqlite.db.SupportSQLiteOpenHelper$Configuration$Builder callback(androidx.sqlite.db.SupportSQLiteOpenHelper$Callback);
    androidx.sqlite.db.SupportSQLiteOpenHelper$Configuration$Builder name(java.lang.String);
}
-keep,includedescriptorclasses class androidx.sqlite.db.SupportSQLiteOpenHelper$Configuration$Companion {
    androidx.sqlite.db.SupportSQLiteOpenHelper$Configuration$Builder builder(android.content.Context);
}
-keep,includedescriptorclasses class androidx.sqlite.db.SupportSQLiteOpenHelper$Configuration {
    androidx.sqlite.db.SupportSQLiteOpenHelper$Configuration$Companion Companion;
}
-keep,includedescriptorclasses interface androidx.sqlite.db.SupportSQLiteOpenHelper$Factory {
    androidx.sqlite.db.SupportSQLiteOpenHelper create(androidx.sqlite.db.SupportSQLiteOpenHelper$Configuration);
}
-keep,includedescriptorclasses interface androidx.sqlite.db.SupportSQLiteOpenHelper {
    androidx.sqlite.db.SupportSQLiteDatabase getWritableDatabase();
    void close();
}
-keep,includedescriptorclasses class androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory {
    <init>();
    androidx.sqlite.db.SupportSQLiteOpenHelper create(androidx.sqlite.db.SupportSQLiteOpenHelper$Configuration);
}
-keep,includedescriptorclasses class androidx.tracing.Trace {
    void beginSection(java.lang.String);
    void endSection();
    void forceEnableAppTracing();
}
-keep,includedescriptorclasses class androidx.viewpager2.widget.ViewPager2 {
    int getCurrentItem();
}
-keep,includedescriptorclasses class com.google.android.mms.pdu_alt.EncodedStringValue {
    <init>(java.lang.String);
}
-keep,includedescriptorclasses class com.google.android.mms.pdu_alt.GenericPdu {
    <init>();
    void setFrom(com.google.android.mms.pdu_alt.EncodedStringValue);
}
-keep,includedescriptorclasses class com.google.android.mms.pdu_alt.MultimediaMessagePdu {
    <init>();
    com.google.android.mms.pdu_alt.PduBody getBody();
    void addTo(com.google.android.mms.pdu_alt.EncodedStringValue);
    void setBody(com.google.android.mms.pdu_alt.PduBody);
    void setDate(long);
}
-keep,includedescriptorclasses class com.google.android.mms.pdu_alt.NotificationInd {
}
-keep,includedescriptorclasses class com.google.android.mms.pdu_alt.PduBody {
    <init>();
    boolean addPart(com.google.android.mms.pdu_alt.PduPart);
    int getPartsNum();
}
-keep,includedescriptorclasses class com.google.android.mms.pdu_alt.PduComposer {
    <init>(android.content.Context,com.google.android.mms.pdu_alt.GenericPdu);
    byte[] make();
}
-keep,includedescriptorclasses class com.google.android.mms.pdu_alt.PduParser {
    <init>(byte[],boolean);
    com.google.android.mms.pdu_alt.GenericPdu parse();
}
-keep,includedescriptorclasses class com.google.android.mms.pdu_alt.PduPart {
    <init>();
    void setCharset(int);
    void setContentId(byte[]);
    void setContentLocation(byte[]);
    void setContentType(byte[]);
    void setData(byte[]);
}
-keep,includedescriptorclasses class com.google.android.mms.pdu_alt.RetrieveConf {
    com.google.android.mms.pdu_alt.PduBody getBody();
}
-keep,includedescriptorclasses class com.google.android.mms.pdu_alt.SendReq {
    <init>();
    void addTo(com.google.android.mms.pdu_alt.EncodedStringValue);
    void setBody(com.google.android.mms.pdu_alt.PduBody);
    void setDate(long);
    void setFrom(com.google.android.mms.pdu_alt.EncodedStringValue);
}
-keep,includedescriptorclasses interface com.google.errorprone.annotations.CanIgnoreReturnValue {
}
-keep,includedescriptorclasses interface com.google.errorprone.annotations.InlineMe {
}
-keep,includedescriptorclasses interface com.google.errorprone.annotations.MustBeClosed {
}
-keep,includedescriptorclasses class com.shomer.messages.R$id {
    int body;
    int btnBack;
    int btnOverflow;
    int composeInput;
    int convoList;
    int mediaCounter;
    int mediaName;
    int mediaStatus;
    int msgList;
    int pageImage;
    int pageLabel;
    int pager;
}
-keep,includedescriptorclasses class com.shomer.messages.R$string {
    int media_counter;
    int mms_downloading;
}
-keep,includedescriptorclasses class com.shomer.messages.data.AppDb$Companion {
    androidx.room.migration.Migration getMIGRATION_14_15$app_debug();
}
-keep,includedescriptorclasses class com.shomer.messages.data.AppDb {
    com.shomer.messages.data.AppDb$Companion Companion;
    com.shomer.messages.data.ConversationDao conversations();
    com.shomer.messages.data.ElementDao elements();
    com.shomer.messages.data.IncomingEventDao incomingEvents();
    com.shomer.messages.data.MessageDao messages();
    com.shomer.messages.data.OutgoingDispatchDao dispatches();
    com.shomer.messages.data.PartDao parts();
    void close();
}
-keep,includedescriptorclasses class com.shomer.messages.data.AppDb_Impl {
    com.shomer.messages.data.ConversationDao conversations();
    com.shomer.messages.data.ElementDao elements();
    com.shomer.messages.data.IncomingEventDao incomingEvents();
    com.shomer.messages.data.MessageDao messages();
    com.shomer.messages.data.OutgoingDispatchDao dispatches();
    com.shomer.messages.data.PartDao parts();
}
-keep,includedescriptorclasses interface com.shomer.messages.data.ConversationDao {
    java.lang.Object byId(long,kotlin.coroutines.Continuation);
    java.lang.Object byKey(java.lang.String,kotlin.coroutines.Continuation);
    java.lang.Object delete(long,kotlin.coroutines.Continuation);
    java.lang.Object insert(com.shomer.messages.data.ConversationEntity,kotlin.coroutines.Continuation);
    java.lang.Object setFiltered(long,boolean,boolean,kotlin.coroutines.Continuation);
    java.lang.Object visible(kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class com.shomer.messages.data.ConversationDao_Impl {
    java.lang.Object byId(long,kotlin.coroutines.Continuation);
    java.lang.Object byKey(java.lang.String,kotlin.coroutines.Continuation);
    java.lang.Object delete(long,kotlin.coroutines.Continuation);
    java.lang.Object insert(com.shomer.messages.data.ConversationEntity,kotlin.coroutines.Continuation);
    java.lang.Object setFiltered(long,boolean,boolean,kotlin.coroutines.Continuation);
    java.lang.Object visible(kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class com.shomer.messages.data.ConversationEntity {
    <init>(long,java.lang.String,java.lang.String,java.lang.String,java.lang.String,boolean,int,java.lang.String,java.lang.String,long,boolean,int,boolean,boolean,boolean,boolean,boolean,java.lang.String,java.lang.String,int,boolean,boolean,int,kotlin.jvm.internal.DefaultConstructorMarker);
    com.shomer.messages.data.ConversationEntity copy$default(com.shomer.messages.data.ConversationEntity,long,java.lang.String,java.lang.String,java.lang.String,java.lang.String,boolean,int,java.lang.String,java.lang.String,long,boolean,int,boolean,boolean,boolean,boolean,boolean,java.lang.String,java.lang.String,int,boolean,boolean,int,java.lang.Object);
    int getUnreadCount();
    java.lang.String getDraft();
    java.lang.String getSnippet();
    long getId();
    long getSnippetDate();
}
-keep,includedescriptorclasses class com.shomer.messages.data.DatabaseRecovery {
    com.shomer.messages.data.DatabaseRecovery INSTANCE;
    java.lang.Object ready(android.content.Context,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses interface com.shomer.messages.data.ElementDao {
    java.lang.Object deleteByMessage(long,kotlin.coroutines.Continuation);
    java.lang.Object insertAll(java.util.List,kotlin.coroutines.Continuation);
    java.lang.Object visibleByMessages(java.util.List,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class com.shomer.messages.data.ElementDao_Impl {
    java.lang.Object deleteByMessage(long,kotlin.coroutines.Continuation);
    java.lang.Object insertAll(java.util.List,kotlin.coroutines.Continuation);
    java.lang.Object visibleByMessages(java.util.List,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class com.shomer.messages.data.ElementEntity {
    <init>(long,long,int,java.lang.String,int,kotlin.jvm.internal.DefaultConstructorMarker);
}
-keep,includedescriptorclasses class com.shomer.messages.data.IncomingEvent {
    <init>(long,java.lang.String,int,java.lang.String,java.lang.String,long,int,long,java.lang.String,byte[],boolean,java.lang.Long,java.lang.Long,java.lang.Long,int,long,int,kotlin.jvm.internal.DefaultConstructorMarker);
    boolean getProviderStarted();
    java.lang.Long getProviderId();
    long getId();
}
-keep,includedescriptorclasses interface com.shomer.messages.data.IncomingEventDao {
    java.lang.Object beginProvider(long,kotlin.coroutines.Continuation);
    java.lang.Object byId(long,kotlin.coroutines.Continuation);
    java.lang.Object count(kotlin.coroutines.Continuation);
    java.lang.Object due(int,long,int,kotlin.coroutines.Continuation);
    java.lang.Object rememberProvider(long,long,kotlin.coroutines.Continuation);
    java.lang.Object remove(long,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class com.shomer.messages.data.IncomingEventDao_Impl {
    java.lang.Object beginProvider(long,kotlin.coroutines.Continuation);
    java.lang.Object byId(long,kotlin.coroutines.Continuation);
    java.lang.Object count(kotlin.coroutines.Continuation);
    java.lang.Object due(int,long,int,kotlin.coroutines.Continuation);
    java.lang.Object rememberProvider(long,long,kotlin.coroutines.Continuation);
    java.lang.Object remove(long,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class com.shomer.messages.data.LocalAdmissionEvidence {
    void setAcceptedId(java.lang.Long);
    void setStarted(boolean);
}
-keep,includedescriptorclasses class com.shomer.messages.data.MessageDao$DefaultImpls {
    java.lang.Object search$default(com.shomer.messages.data.MessageDao,java.lang.String,boolean,boolean,java.lang.String,kotlin.coroutines.Continuation,int,java.lang.Object);
    java.lang.Object searchCodes$default(com.shomer.messages.data.MessageDao,java.lang.String,boolean,boolean,java.lang.String,kotlin.coroutines.Continuation,int,java.lang.Object);
}
-keep,includedescriptorclasses interface com.shomer.messages.data.MessageDao {
    java.lang.Object byId(long,kotlin.coroutines.Continuation);
    java.lang.Object clearPasses(kotlin.coroutines.Continuation);
    java.lang.Object hardDelete(long,kotlin.coroutines.Continuation);
    java.lang.Object hasOutboundAfter(long,long,long,long,kotlin.coroutines.Continuation);
    java.lang.Object hasOutboundAfterExcept(long,long,long,long,long,kotlin.coroutines.Continuation);
    java.lang.Object insert(com.shomer.messages.data.MessageEntity,kotlin.coroutines.Continuation);
    java.lang.Object latest(long,int,kotlin.coroutines.Continuation);
    java.lang.Object newerThan(long,long,long,int,kotlin.coroutines.Continuation);
    java.lang.Object newest(long,kotlin.coroutines.Continuation);
    java.lang.Object newestForAutoReply(long,kotlin.coroutines.Continuation);
    java.lang.Object newestPass(long,kotlin.coroutines.Continuation);
    java.lang.Object newestRaw(long,kotlin.coroutines.Continuation);
    java.lang.Object providerCandidates(long,boolean,kotlin.coroutines.Continuation);
    java.lang.Object setMmsTransferState(long,java.lang.String,java.lang.String,int,kotlin.coroutines.Continuation);
    java.lang.Object visibleById(long,long,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class com.shomer.messages.data.MessageDao_Impl {
    java.lang.Object byId(long,kotlin.coroutines.Continuation);
    java.lang.Object clearPasses(kotlin.coroutines.Continuation);
    java.lang.Object hardDelete(long,kotlin.coroutines.Continuation);
    java.lang.Object hasOutboundAfter(long,long,long,long,kotlin.coroutines.Continuation);
    java.lang.Object hasOutboundAfterExcept(long,long,long,long,long,kotlin.coroutines.Continuation);
    java.lang.Object insert(com.shomer.messages.data.MessageEntity,kotlin.coroutines.Continuation);
    java.lang.Object latest(long,int,kotlin.coroutines.Continuation);
    java.lang.Object newerThan(long,long,long,int,kotlin.coroutines.Continuation);
    java.lang.Object newest(long,kotlin.coroutines.Continuation);
    java.lang.Object newestForAutoReply(long,kotlin.coroutines.Continuation);
    java.lang.Object newestPass(long,kotlin.coroutines.Continuation);
    java.lang.Object newestRaw(long,kotlin.coroutines.Continuation);
    java.lang.Object providerCandidates(long,boolean,kotlin.coroutines.Continuation);
    java.lang.Object setMmsTransferState(long,java.lang.String,java.lang.String,int,kotlin.coroutines.Continuation);
    java.lang.Object visibleById(long,long,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class com.shomer.messages.data.MessageEntity {
    <init>(long,long,java.lang.String,java.lang.String,long,boolean,int,boolean,boolean,java.lang.Long,boolean,int,java.lang.Long,boolean,java.lang.String,java.lang.String,boolean,java.lang.Long,boolean,java.lang.String,int,boolean,java.lang.String,java.lang.String,boolean,int,int,boolean,java.lang.String,boolean,boolean,boolean,int,int,int,kotlin.jvm.internal.DefaultConstructorMarker);
    boolean getMmsIncomplete();
    boolean isMine();
    boolean isMms();
    com.shomer.messages.data.MessageEntity copy$default(com.shomer.messages.data.MessageEntity,long,long,java.lang.String,java.lang.String,long,boolean,int,boolean,boolean,java.lang.Long,boolean,int,java.lang.Long,boolean,java.lang.String,java.lang.String,boolean,java.lang.Long,boolean,java.lang.String,int,boolean,java.lang.String,java.lang.String,boolean,int,int,boolean,java.lang.String,boolean,boolean,boolean,int,int,int,java.lang.Object);
    int getMmsTransferState();
    int getStatus();
    java.lang.Long getTelephonyId();
    java.lang.String getBody();
    java.lang.String getDeliveryDebug();
    java.lang.String getFilterCode();
    long getId();
}
-keep,includedescriptorclasses class com.shomer.messages.data.MmsStub {
    boolean isStub(java.lang.String);
    com.shomer.messages.data.MmsStub INSTANCE;
    java.lang.String encode(java.lang.String,java.lang.String,int);
    java.lang.String pendingBody();
}
-keep,includedescriptorclasses class com.shomer.messages.data.NativeCopyDeletion$Locator {
    long getId();
}
-keep,includedescriptorclasses class com.shomer.messages.data.NativeCopyDeletion {
    com.shomer.messages.data.NativeCopyDeletion INSTANCE;
    java.lang.Object complete$default(com.shomer.messages.data.NativeCopyDeletion,java.util.List,boolean,boolean,kotlin.jvm.functions.Function2,kotlin.jvm.functions.Function2,kotlin.jvm.functions.Function2,kotlin.jvm.functions.Function2,kotlin.coroutines.Continuation,int,java.lang.Object);
    java.util.List proofs(com.shomer.messages.data.MessageEntity,java.util.List);
}
-keep,includedescriptorclasses class com.shomer.messages.data.NotesChat {
    boolean isNotes(com.shomer.messages.data.ConversationEntity);
    com.shomer.messages.data.NotesChat INSTANCE;
    java.lang.Object ensure(android.content.Context,com.shomer.messages.data.AppDb,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class com.shomer.messages.data.OutgoingDispatch {
    <init>(long,java.lang.String,java.lang.String,boolean,java.lang.String,java.lang.String,java.lang.Long,java.lang.Long,java.lang.String,int,java.lang.String,int,kotlin.jvm.internal.DefaultConstructorMarker);
}
-keep,includedescriptorclasses interface com.shomer.messages.data.OutgoingDispatchDao {
    java.lang.Object forMessage(long,kotlin.coroutines.Continuation);
    java.lang.Object put(com.shomer.messages.data.OutgoingDispatch,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class com.shomer.messages.data.OutgoingDispatchDao_Impl {
    java.lang.Object forMessage(long,kotlin.coroutines.Continuation);
    java.lang.Object put(com.shomer.messages.data.OutgoingDispatch,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses interface com.shomer.messages.data.PartDao {
    java.lang.Object byMessage(long,kotlin.coroutines.Continuation);
    java.lang.Object deleteByMessage(long,kotlin.coroutines.Continuation);
    java.lang.Object insert(com.shomer.messages.data.PartEntity,kotlin.coroutines.Continuation);
    java.lang.Object visibleByMessages(java.util.List,kotlin.coroutines.Continuation);
    java.lang.Object visiblePart(long,long,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class com.shomer.messages.data.PartDao_Impl {
    java.lang.Object byMessage(long,kotlin.coroutines.Continuation);
    java.lang.Object deleteByMessage(long,kotlin.coroutines.Continuation);
    java.lang.Object insert(com.shomer.messages.data.PartEntity,kotlin.coroutines.Continuation);
    java.lang.Object visibleByMessages(java.util.List,kotlin.coroutines.Continuation);
    java.lang.Object visiblePart(long,long,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class com.shomer.messages.data.PartEntity {
    <init>(long,long,java.lang.String,java.lang.String,java.lang.String,long,int,int,int,kotlin.jvm.internal.DefaultConstructorMarker);
    java.lang.String getFileName();
    java.lang.String getMimeType();
    long getId();
}
-keep,includedescriptorclasses class com.shomer.messages.data.ProviderMessageIdentity$Snapshot {
    <init>(long,boolean,java.util.Map);
    java.lang.String getFingerprint();
    long getId();
}
-keep,includedescriptorclasses class com.shomer.messages.data.ProviderMessageIdentity {
    com.shomer.messages.data.ProviderMessageIdentity INSTANCE;
    java.lang.String incomingSmsDigest(int,java.lang.String,java.lang.Object[]);
}
-keep,includedescriptorclasses class com.shomer.messages.data.Repo$Companion {
    com.shomer.messages.data.Repo get(android.content.Context);
}
-keep,includedescriptorclasses class com.shomer.messages.data.Repo {
    com.shomer.messages.data.AppDb getDb();
    com.shomer.messages.data.Repo$Companion Companion;
    java.lang.Object writeCompleteAttachment$app_debug(com.shomer.messages.data.PartEntity,java.io.OutputStream,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class com.shomer.messages.data.SearchRow {
    java.lang.String getBody();
}
-keep,includedescriptorclasses class com.shomer.messages.notify.NotificationOpenActivity {
}
-keep,includedescriptorclasses class com.shomer.messages.sms.IncomingCarrierHooks {
    com.shomer.messages.sms.IncomingCarrierHooks INSTANCE;
    void installForInstrumentation(com.shomer.messages.sms.IncomingMmsCarrier);
}
-keep,includedescriptorclasses interface com.shomer.messages.sms.IncomingMmsCarrier {
    boolean hasLine(int);
    void acknowledge(android.content.Context,int,android.net.Uri);
    void download(android.content.Context,int,java.lang.String,android.net.Uri,android.os.Bundle,android.app.PendingIntent);
}
-keep,includedescriptorclasses class com.shomer.messages.sms.IncomingQueue {
    com.shomer.messages.sms.IncomingQueue INSTANCE;
    java.lang.Object admit$default(com.shomer.messages.sms.IncomingQueue,android.content.Context,com.shomer.messages.data.IncomingEvent,java.lang.Long,kotlin.coroutines.Continuation,int,java.lang.Object);
    java.lang.Object admitEvent$app_debug(com.shomer.messages.data.AppDb,com.shomer.messages.data.IncomingEvent,kotlin.coroutines.Continuation);
    java.lang.String eventKey(java.lang.String);
}
-keep,includedescriptorclasses class com.shomer.messages.ui.ChatNavigation {
    boolean open$default(com.shomer.messages.ui.ChatNavigation,android.app.Activity,com.shomer.messages.ui.ChatRoute,boolean,boolean,int,java.lang.Object);
    com.shomer.messages.ui.ChatNavigation INSTANCE;
}
-keep,includedescriptorclasses class com.shomer.messages.ui.ChatRoute {
    <init>(long,long,boolean,boolean,java.lang.String,java.lang.String,int,kotlin.jvm.internal.DefaultConstructorMarker);
}
-keep,includedescriptorclasses class com.shomer.messages.ui.ComposeAdmissionJournal$Entry {
    com.shomer.messages.ui.ComposeAdmissionJournal$Owner getOwner();
    com.shomer.messages.ui.ComposeAdmissionJournal$State getState();
    java.lang.String getToken();
}
-keep,includedescriptorclasses class com.shomer.messages.ui.ComposeAdmissionJournal$Lookup$Found {
    com.shomer.messages.ui.ComposeAdmissionJournal$Entry getEntry();
}
-keep,includedescriptorclasses interface com.shomer.messages.ui.ComposeAdmissionJournal$Lookup {
}
-keep,includedescriptorclasses class com.shomer.messages.ui.ComposeAdmissionJournal$Owner {
}
-keep,includedescriptorclasses class com.shomer.messages.ui.ComposeAdmissionJournal$Receipt {
    <init>(long,long);
}
-keep,includedescriptorclasses class com.shomer.messages.ui.ComposeAdmissionJournal$State {
    com.shomer.messages.ui.ComposeAdmissionJournal$State ARMED;
}
-keep,includedescriptorclasses class com.shomer.messages.ui.ComposeAdmissionJournal {
    boolean accept(com.shomer.messages.ui.ComposeAdmissionJournal$Owner,java.lang.String,com.shomer.messages.ui.ComposeAdmissionJournal$Receipt);
    com.shomer.messages.ui.ComposeAdmissionJournal$Lookup lookupThread(long);
}
-keep,includedescriptorclasses class com.shomer.messages.ui.FilteredThreadAccess {
    com.shomer.messages.ui.FilteredThreadAccess INSTANCE;
    java.lang.String issue(long);
}
-keep,includedescriptorclasses class com.shomer.messages.ui.ForwardHandoff$State {
    <init>(java.lang.String,java.util.List,java.util.List,java.lang.String,int,int,int,int,kotlin.jvm.internal.DefaultConstructorMarker);
    java.lang.String getText();
}
-keep,includedescriptorclasses class com.shomer.messages.ui.MainActivity {
}
-keep,includedescriptorclasses class com.shomer.messages.ui.MediaViewerActivity {
}
-keep,includedescriptorclasses class com.shomer.messages.ui.MessageKeyActivity {
}
-keep,includedescriptorclasses class com.shomer.messages.ui.MessageRow {
    com.shomer.messages.data.MessageEntity getMsg();
    java.util.List getParts();
}
-keep,includedescriptorclasses class com.shomer.messages.ui.PrivateComposeAdmissionStore {
    com.shomer.messages.ui.ComposeAdmissionJournal journal(android.content.Context);
    com.shomer.messages.ui.PrivateComposeAdmissionStore INSTANCE;
}
-keep,includedescriptorclasses class com.shomer.messages.ui.ThreadActivity {
    long navigationConversation$app_debug();
}
-keep,includedescriptorclasses class com.shomer.messages.ui.ThreadAdmission$Resolution {
    boolean getEditable();
    java.lang.Long getAcceptedId();
}
-keep,includedescriptorclasses class com.shomer.messages.ui.ThreadAdmission {
    <init>(android.content.Context,kotlin.jvm.functions.Function5);
    com.shomer.messages.ui.ThreadAdmission$Resolution recover(long);
    java.lang.Object submit(long,com.shomer.messages.util.Prefs$StoredDraft,com.shomer.messages.util.Prefs$StoredDraft,com.shomer.messages.ui.ForwardHandoff$State,java.lang.Long,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class com.shomer.messages.ui.ThreadSnapshotReader {
    com.shomer.messages.ui.ThreadSnapshotReader INSTANCE;
    java.lang.Object read$default(com.shomer.messages.ui.ThreadSnapshotReader,com.shomer.messages.data.AppDb,com.shomer.messages.data.ConversationEntity,java.util.List,boolean,kotlin.coroutines.Continuation,int,java.lang.Object);
}
-keep,includedescriptorclasses class com.shomer.messages.ui.ZoomImageView {
    boolean isZoomedIn();
}
-keep,includedescriptorclasses class com.shomer.messages.util.AutoReply$Decision {
    java.lang.String getText();
}
-keep,includedescriptorclasses class com.shomer.messages.util.AutoReply$EligibilityReason {
    com.shomer.messages.util.AutoReply$EligibilityReason CHANNEL_DISABLED;
    com.shomer.messages.util.AutoReply$EligibilityReason HIDDEN;
    com.shomer.messages.util.AutoReply$EligibilityReason KEYWORD;
    com.shomer.messages.util.AutoReply$EligibilityReason NEVER_OVERRIDE;
    com.shomer.messages.util.AutoReply$EligibilityReason VERIFICATION;
}
-keep,includedescriptorclasses class com.shomer.messages.util.AutoReply {
    boolean arm$app_debug(com.shomer.messages.util.Prefs,com.shomer.messages.util.AutoReply$Decision);
    boolean recordAccepted$app_debug(com.shomer.messages.util.Prefs,com.shomer.messages.util.AutoReply$Decision);
    com.shomer.messages.util.AutoReply INSTANCE;
    com.shomer.messages.util.AutoReply$Decision decide$app_debug$default(com.shomer.messages.util.AutoReply,com.shomer.messages.util.Prefs,com.shomer.messages.data.ConversationEntity,com.shomer.messages.data.MessageEntity,boolean,int,java.lang.Object);
    com.shomer.messages.util.AutoReply$Decision decide$app_debug(com.shomer.messages.util.Prefs,com.shomer.messages.data.ConversationEntity,com.shomer.messages.data.MessageEntity,boolean);
    com.shomer.messages.util.AutoReply$EligibilityReason eligibilityReason$app_debug(com.shomer.messages.util.Prefs,com.shomer.messages.data.ConversationEntity,com.shomer.messages.data.MessageEntity,boolean);
    java.util.Set overrideKeys$app_debug(com.shomer.messages.util.Prefs,java.lang.String);
}
-keep,includedescriptorclasses class com.shomer.messages.util.AutoReplyDate {
    <init>(int,int,int);
}
-keep,includedescriptorclasses class com.shomer.messages.util.AutoReplyRepeat {
    com.shomer.messages.util.AutoReplyRepeat DAILY;
    com.shomer.messages.util.AutoReplyRepeat MONTHLY;
    com.shomer.messages.util.AutoReplyRepeat ONCE;
}
-keep,includedescriptorclasses class com.shomer.messages.util.AutoReplySchedule {
    <init>(int,int,com.shomer.messages.util.AutoReplyRepeat,java.lang.String,java.util.Set,com.shomer.messages.util.AutoReplyDate,java.lang.Integer,int,kotlin.jvm.internal.DefaultConstructorMarker);
    com.shomer.messages.util.AutoReplyRepeat getRepeat();
    com.shomer.messages.util.AutoReplySchedule copy$default(com.shomer.messages.util.AutoReplySchedule,int,int,com.shomer.messages.util.AutoReplyRepeat,java.lang.String,java.util.Set,com.shomer.messages.util.AutoReplyDate,java.lang.Integer,int,java.lang.Object);
    int getStartMin();
    java.lang.String getMessage();
    java.util.Set getDays();
}
-keep,includedescriptorclasses class com.shomer.messages.util.AutoReplyScheduleStore$Entry {
    com.shomer.messages.util.AutoReplySchedule getSchedule();
    int getIndex();
}
-keep,includedescriptorclasses class com.shomer.messages.util.AutoReplyScheduleStore$Snapshot {
    boolean getValidDocument();
    int getUnreadable();
    java.lang.String replace(java.lang.Integer,com.shomer.messages.util.AutoReplySchedule);
    java.util.List getEntries();
}
-keep,includedescriptorclasses class com.shomer.messages.util.AutoReplyScheduleStore {
    com.shomer.messages.util.AutoReplyScheduleStore INSTANCE;
    com.shomer.messages.util.AutoReplyScheduleStore$Snapshot read(java.lang.String);
}
-keep,includedescriptorclasses class com.shomer.messages.util.Prefs$Companion {
    com.shomer.messages.util.Prefs get(android.content.Context);
}
-keep,includedescriptorclasses class com.shomer.messages.util.Prefs$StoredDraft {
    boolean getHasContent();
    com.shomer.messages.util.Prefs$StoredDraft copy$default(com.shomer.messages.util.Prefs$StoredDraft,java.lang.String,java.lang.String,int,int,long,java.lang.String,java.lang.String,java.lang.Integer,int,java.lang.Object);
    java.lang.String getText();
    long getGeneration();
}
-keep,includedescriptorclasses class com.shomer.messages.util.Prefs {
    <init>(android.content.Context);
    android.content.SharedPreferences getSp();
    boolean getNotesEnabled();
    boolean invalidateDraft$app_debug$default(com.shomer.messages.util.Prefs,long,java.lang.Long,int,java.lang.Object);
    boolean saveThreadDraft$app_debug(long,com.shomer.messages.util.Prefs$StoredDraft,com.shomer.messages.util.Prefs$StoredDraft,boolean);
    boolean updateArOverride$app_debug(java.lang.String,boolean,java.lang.String);
    com.shomer.messages.util.Prefs$Companion Companion;
    com.shomer.messages.util.Prefs$StoredDraft storedDraft$app_debug(long);
    void setArBlockedEnabled(boolean);
    void setArBlockedMessage(java.lang.String);
    void setArEnabled(boolean);
    void setArMessage(java.lang.String);
    void setBatteryPromptShown(boolean);
    void setChatFilterMode(java.lang.String);
    void setImportDone(boolean);
    void setPermissionsAsked(boolean);
    void setSoftkeySetupDone(boolean);
}
-keep,includedescriptorclasses class com.shomer.messages.util.VerificationCodes$Confidence {
    com.shomer.messages.util.VerificationCodes$Confidence STRUCTURED;
}
-keep,includedescriptorclasses class com.shomer.messages.util.VerificationCodes$Extraction {
    com.shomer.messages.util.VerificationCodes$Confidence getConfidence();
    com.shomer.messages.util.VerificationCodes$Reason getReason();
    java.lang.String getToken();
}
-keep,includedescriptorclasses class com.shomer.messages.util.VerificationCodes$Reason {
    com.shomer.messages.util.VerificationCodes$Reason OTP_HANDLE;
}
-keep,includedescriptorclasses class com.shomer.messages.util.VerificationCodes {
    boolean isCode(java.lang.String);
    boolean shouldSuppressAutoReply(java.lang.String);
    com.shomer.messages.util.VerificationCodes INSTANCE;
    com.shomer.messages.util.VerificationCodes$Extraction extract(java.lang.String);
}
-keep,includedescriptorclasses interface kotlin.Lazy {
    java.lang.Object getValue();
}
-keep,includedescriptorclasses class kotlin.LazyKt {
    kotlin.Lazy lazy(kotlin.jvm.functions.Function0);
}
-keep,includedescriptorclasses class kotlin.LazyKt__LazyJVMKt {
    kotlin.Lazy lazy(kotlin.jvm.functions.Function0);
}
-keep,includedescriptorclasses interface kotlin.Metadata {
}
-keep,includedescriptorclasses class kotlin.Pair {
    java.lang.Object component1();
    java.lang.Object component2();
    java.lang.Object getFirst();
    java.lang.Object getSecond();
}
-keep,includedescriptorclasses class kotlin.Result$Companion {
}
-keep,includedescriptorclasses class kotlin.Result {
    java.lang.Object constructor-impl(java.lang.Object);
    java.lang.Object unbox-impl();
    java.lang.Throwable exceptionOrNull-impl(java.lang.Object);
    kotlin.Result box-impl(java.lang.Object);
    kotlin.Result$Companion Companion;
}
-keep,includedescriptorclasses class kotlin.ResultKt {
    java.lang.Object createFailure(java.lang.Throwable);
    void throwOnFailure(java.lang.Object);
}
-keep,includedescriptorclasses class kotlin.TuplesKt {
    kotlin.Pair to(java.lang.Object,java.lang.Object);
}
-keep,includedescriptorclasses class kotlin.Unit {
    kotlin.Unit INSTANCE;
}
-keep,includedescriptorclasses class kotlin.collections.CollectionsKt {
    boolean addAll(java.util.Collection,java.lang.Iterable);
    int collectionSizeOrDefault(java.lang.Iterable,int);
    java.lang.Object first(java.util.List);
    java.lang.Object single(java.util.List);
    java.lang.Object singleOrNull(java.util.List);
    java.lang.String joinToString$default(java.lang.Iterable,java.lang.CharSequence,java.lang.CharSequence,java.lang.CharSequence,int,java.lang.CharSequence,kotlin.jvm.functions.Function1,int,java.lang.Object);
    java.util.List build(java.util.List);
    java.util.List createListBuilder();
    java.util.List distinct(java.lang.Iterable);
    java.util.List emptyList();
    java.util.List filterNotNull(java.lang.Iterable);
    java.util.List listOf(java.lang.Object);
    java.util.List listOf(java.lang.Object[]);
    java.util.List reversed(java.lang.Iterable);
    java.util.List toList(java.lang.Iterable);
    java.util.List zip(java.lang.Iterable,java.lang.Iterable);
    java.util.Set toSet(java.lang.Iterable);
    void throwCountOverflow();
}
-keep,includedescriptorclasses class kotlin.collections.CollectionsKt__CollectionsJVMKt {
    java.util.List build(java.util.List);
    java.util.List createListBuilder();
    java.util.List listOf(java.lang.Object);
}
-keep,includedescriptorclasses class kotlin.collections.CollectionsKt__CollectionsKt {
    java.util.List emptyList();
    java.util.List listOf(java.lang.Object[]);
    void throwCountOverflow();
}
-keep,includedescriptorclasses class kotlin.collections.CollectionsKt__IterablesKt {
    int collectionSizeOrDefault(java.lang.Iterable,int);
}
-keep,includedescriptorclasses class kotlin.collections.CollectionsKt__MutableCollectionsKt {
    boolean addAll(java.util.Collection,java.lang.Iterable);
}
-keep,includedescriptorclasses class kotlin.collections.CollectionsKt___CollectionsKt {
    java.lang.Object first(java.util.List);
    java.lang.Object single(java.util.List);
    java.lang.Object singleOrNull(java.util.List);
    java.lang.String joinToString$default(java.lang.Iterable,java.lang.CharSequence,java.lang.CharSequence,java.lang.CharSequence,int,java.lang.CharSequence,kotlin.jvm.functions.Function1,int,java.lang.Object);
    java.util.List distinct(java.lang.Iterable);
    java.util.List filterNotNull(java.lang.Iterable);
    java.util.List reversed(java.lang.Iterable);
    java.util.List toList(java.lang.Iterable);
    java.util.List zip(java.lang.Iterable,java.lang.Iterable);
    java.util.Set toSet(java.lang.Iterable);
}
-keep,includedescriptorclasses class kotlin.collections.IntIterator {
    int nextInt();
}
-keep,includedescriptorclasses class kotlin.collections.MapsKt {
    java.util.Map mapOf(kotlin.Pair[]);
    java.util.Map mutableMapOf(kotlin.Pair[]);
    java.util.Map toMap(java.lang.Iterable);
}
-keep,includedescriptorclasses class kotlin.collections.MapsKt__MapsKt {
    java.util.Map mapOf(kotlin.Pair[]);
    java.util.Map mutableMapOf(kotlin.Pair[]);
    java.util.Map toMap(java.lang.Iterable);
}
-keep,includedescriptorclasses class kotlin.collections.SetsKt {
    java.util.Set setOf(java.lang.Object[]);
}
-keep,includedescriptorclasses class kotlin.collections.SetsKt__SetsKt {
    java.util.Set setOf(java.lang.Object[]);
}
-keep,includedescriptorclasses interface kotlin.coroutines.Continuation {
}
-keep,includedescriptorclasses interface kotlin.coroutines.CoroutineContext {
}
-keep,includedescriptorclasses class kotlin.coroutines.intrinsics.IntrinsicsKt {
    java.lang.Object getCOROUTINE_SUSPENDED();
}
-keep,includedescriptorclasses class kotlin.coroutines.intrinsics.IntrinsicsKt__IntrinsicsKt {
    java.lang.Object getCOROUTINE_SUSPENDED();
}
-keep,includedescriptorclasses class kotlin.coroutines.jvm.internal.BaseContinuationImpl {
    <init>(kotlin.coroutines.Continuation);
    java.lang.Object invokeSuspend(java.lang.Object);
    kotlin.coroutines.Continuation create(java.lang.Object,kotlin.coroutines.Continuation);
    kotlin.coroutines.Continuation create(kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class kotlin.coroutines.jvm.internal.Boxing {
    java.lang.Boolean boxBoolean(boolean);
    java.lang.Integer boxInt(int);
    java.lang.Long boxLong(long);
}
-keep,includedescriptorclasses class kotlin.coroutines.jvm.internal.ContinuationImpl {
    <init>(kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses interface kotlin.coroutines.jvm.internal.DebugMetadata {
}
-keep,includedescriptorclasses class kotlin.coroutines.jvm.internal.SuspendLambda {
    <init>(int,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class kotlin.io.CloseableKt {
    void closeFinally(java.io.Closeable,java.lang.Throwable);
}
-keep,includedescriptorclasses interface kotlin.jvm.JvmStatic {
}
-keep,includedescriptorclasses interface kotlin.jvm.functions.Function0 {
    java.lang.Object invoke();
}
-keep,includedescriptorclasses interface kotlin.jvm.functions.Function1 {
    java.lang.Object invoke(java.lang.Object);
}
-keep,includedescriptorclasses interface kotlin.jvm.functions.Function2 {
    java.lang.Object invoke(java.lang.Object,java.lang.Object);
}
-keep,includedescriptorclasses interface kotlin.jvm.functions.Function5 {
    java.lang.Object invoke(java.lang.Object,java.lang.Object,java.lang.Object,java.lang.Object,java.lang.Object);
}
-keep,includedescriptorclasses class kotlin.jvm.internal.DefaultConstructorMarker {
}
-keep,includedescriptorclasses class kotlin.jvm.internal.Intrinsics {
    boolean areEqual(java.lang.Object,java.lang.Object);
    void checkNotNull(java.lang.Object);
    void checkNotNull(java.lang.Object,java.lang.String);
    void checkNotNullExpressionValue(java.lang.Object,java.lang.String);
    void checkNotNullParameter(java.lang.Object,java.lang.String);
}
-keep,includedescriptorclasses class kotlin.jvm.internal.Lambda {
    <init>(int);
}
-keep,includedescriptorclasses class kotlin.jvm.internal.Ref$BooleanRef {
    <init>();
    boolean element;
}
-keep,includedescriptorclasses class kotlin.jvm.internal.Ref$IntRef {
    <init>();
    int element;
}
-keep,includedescriptorclasses class kotlin.jvm.internal.Ref$ObjectRef {
    <init>();
    java.lang.Object element;
}
-keep,includedescriptorclasses interface kotlin.jvm.internal.SourceDebugExtension {
}
-keep,includedescriptorclasses class kotlin.ranges.IntRange {
}
-keep,includedescriptorclasses class kotlin.ranges.RangesKt {
    kotlin.ranges.IntRange until(int,int);
}
-keep,includedescriptorclasses class kotlin.ranges.RangesKt___RangesKt {
    kotlin.ranges.IntRange until(int,int);
}
-keep,includedescriptorclasses class kotlin.text.Charsets {
    java.nio.charset.Charset US_ASCII;
    java.nio.charset.Charset UTF_8;
}
-keep,includedescriptorclasses class kotlin.text.StringsKt {
    boolean contains$default(java.lang.CharSequence,java.lang.CharSequence,boolean,int,java.lang.Object);
    boolean contains(java.lang.CharSequence,java.lang.CharSequence,boolean);
    boolean endsWith$default(java.lang.String,java.lang.String,boolean,int,java.lang.Object);
    boolean startsWith$default(java.lang.String,java.lang.String,boolean,int,java.lang.Object);
    java.lang.CharSequence take(java.lang.CharSequence,int);
    java.lang.String repeat(java.lang.CharSequence,int);
    java.lang.String take(java.lang.String,int);
    java.lang.String takeLast(java.lang.String,int);
}
-keep,includedescriptorclasses class kotlin.text.StringsKt__StringsJVMKt {
    boolean endsWith$default(java.lang.String,java.lang.String,boolean,int,java.lang.Object);
    boolean startsWith$default(java.lang.String,java.lang.String,boolean,int,java.lang.Object);
    java.lang.String repeat(java.lang.CharSequence,int);
}
-keep,includedescriptorclasses class kotlin.text.StringsKt__StringsKt {
    boolean contains$default(java.lang.CharSequence,java.lang.CharSequence,boolean,int,java.lang.Object);
    boolean contains(java.lang.CharSequence,java.lang.CharSequence,boolean);
}
-keep,includedescriptorclasses class kotlin.text.StringsKt___StringsKt {
    java.lang.CharSequence take(java.lang.CharSequence,int);
    java.lang.String take(java.lang.String,int);
    java.lang.String takeLast(java.lang.String,int);
}
-keep,includedescriptorclasses class kotlinx.coroutines.BuildersKt {
    java.lang.Object runBlocking$default(kotlin.coroutines.CoroutineContext,kotlin.jvm.functions.Function2,int,java.lang.Object);
    kotlinx.coroutines.Deferred async$default(kotlinx.coroutines.CoroutineScope,kotlin.coroutines.CoroutineContext,kotlinx.coroutines.CoroutineStart,kotlin.jvm.functions.Function2,int,java.lang.Object);
}
-keep,includedescriptorclasses interface kotlinx.coroutines.CompletableDeferred {
    boolean complete(java.lang.Object);
    java.lang.Object await(kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class kotlinx.coroutines.CompletableDeferredKt {
    kotlinx.coroutines.CompletableDeferred CompletableDeferred$default(kotlinx.coroutines.Job,int,java.lang.Object);
}
-keep,includedescriptorclasses class kotlinx.coroutines.CoroutineDispatcher {
}
-keep,includedescriptorclasses interface kotlinx.coroutines.CoroutineScope {
}
-keep,includedescriptorclasses class kotlinx.coroutines.CoroutineStart {
}
-keep,includedescriptorclasses interface kotlinx.coroutines.Deferred {
    java.lang.Object await(kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class kotlinx.coroutines.DelayKt {
    java.lang.Object delay(long,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses class kotlinx.coroutines.Dispatchers {
    kotlinx.coroutines.CoroutineDispatcher getIO();
}
-keep,includedescriptorclasses interface kotlinx.coroutines.Job {
}
-keep,includedescriptorclasses class kotlinx.coroutines.TimeoutCancellationException {
}
-keep,includedescriptorclasses class kotlinx.coroutines.TimeoutKt {
    java.lang.Object withTimeout(long,kotlin.jvm.functions.Function2,kotlin.coroutines.Continuation);
}
-keep,includedescriptorclasses interface kotlinx.coroutines.sync.Mutex {
    java.lang.Object lock(java.lang.Object,kotlin.coroutines.Continuation);
    void unlock(java.lang.Object);
}
-keep,includedescriptorclasses class kotlinx.coroutines.sync.MutexKt {
    kotlinx.coroutines.sync.Mutex Mutex$default(boolean,int,java.lang.Object);
}
-keep,includedescriptorclasses interface org.jetbrains.annotations.NotNull {
}
-keep,includedescriptorclasses interface org.jetbrains.annotations.Nullable {
}
# classes=182 members=451

# File attachment fixture ABI; isolated to the optimized debug test build.
-keep class com.shomer.messages.ui.ComposeAttachments { *; }
-keep class com.shomer.messages.ui.ComposeAttachments$* { *; }
-keep,includedescriptorclasses class com.klinker.android.send_message.SystemMmsSender {
    com.google.android.mms.pdu_alt.PduBody buildBody*(java.lang.String,java.util.List,boolean);
}
-keep,includedescriptorclasses class com.shomer.messages.data.PartEntity {
    java.lang.String getFileName();
}

-keep,includedescriptorclasses class androidx.core.content.FileProvider {
    public static android.net.Uri getUriForFile(android.content.Context,java.lang.String,java.io.File);
}

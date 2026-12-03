# Keep the AIDL-generated binder stubs: the Android binder framework looks up
# the local interface implementation via queryLocalInterface(DESCRIPTOR) and the
# Stub/Proxy classes must not be stripped or renamed by R8.
-keep class com.discord.socialsdk.rpc.** { *; }
-keep interface com.discord.socialsdk.rpc.** { *; }

# kotlinx.serialization companion serializers for the RPC protocol models.
-if @kotlinx.serialization.Serializable class com.himyjan.kizzy.discord_ipc.** {
    public static final ** Companion;
}
-keep class com.himyjan.kizzy.discord_ipc.**$$serializer { *; }

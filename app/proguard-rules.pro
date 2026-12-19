# Keep class/member names: Shizuku resolves the user service by name and
# Compose/miuix use reflection in places. Size savings come from dead-code
# removal, not from obfuscation.
-dontobfuscate

# The user service class is instantiated by Shizuku in another process.
-keep class dev.rikumi.multiroot.UserService {
    public <init>();
    public <init>(android.content.Context);
}
-keep interface dev.rikumi.multiroot.IUserService { *; }
# Keep the AIDL Stub as a real class: R8 otherwise inlines it into UserService
# and removes it, which changes the binder wiring we rely on.
-keep class dev.rikumi.multiroot.IUserService$Stub { *; }

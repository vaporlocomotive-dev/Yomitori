package mihon.app.shizuku;

interface IShellInterface {
    void install(in AssetFileDescriptor apk, in IntentSender intentSender) = 1;
    void installPackage(in AssetFileDescriptor apk, in IntentSender intentSender, String expectedPackageName) = 2;

    void destroy() = 16777114;
}

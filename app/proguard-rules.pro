# Keep WebView JS interface methods
-keepclassmembers class com.pickle.kanaroqlauncher.MainActivity$KanaroBridge {
    @android.webkit.JavascriptInterface <methods>;
}

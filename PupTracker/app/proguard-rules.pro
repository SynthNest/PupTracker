# Keep the JavaScript bridge: its methods are only called by name from the WebView.
-keepclassmembers class com.puptracker.app.MainActivity$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface

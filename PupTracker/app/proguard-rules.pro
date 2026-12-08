# Keep the JavaScript bridges (the app's and the widgets' headless one): their methods are only called by name from
# the WebView.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface

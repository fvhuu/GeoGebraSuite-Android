# Keep @JavascriptInterface methods (referenced reflectively by WebView)
-keepclassmembers class com.geogebra.suite.offline.WebBridge {
    public *;
}

# WebView / JS bridge
-keep class android.webkit.** { *; }

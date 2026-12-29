# JS Bridge 方法必须保留，否则 R8 会删除 @JavascriptInterface 注解的方法
-keepclassmembers class com.geogebra.suite.offline.WebBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.geogebra.suite.offline.WebBridge { *; }

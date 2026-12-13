# Keep JavascriptInterface bridge methods intact if minify is enabled in future
-keepclassmembers class com.zhizhi.reader.ui.reader.ReaderActivity$ZhizhiJsBridge {
    @android.webkit.JavascriptInterface <methods>;
}

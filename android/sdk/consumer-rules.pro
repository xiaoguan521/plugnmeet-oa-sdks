# Keep PlugNmeet SDK public API and WebView JavascriptInterface methods
-keep class com.plugnmeet.sdk.PlugNmeetSDK { *; }
-keep class com.plugnmeet.sdk.PlugNmeetOptions { *; }
-keep class com.plugnmeet.sdk.PlugNmeetOptions$* { *; }
-keep class com.plugnmeet.sdk.PlugNmeetListener { *; }
-keep class com.plugnmeet.sdk.ui.PlugNmeetMeetingActivity { *; }
-keep class com.plugnmeet.sdk.service.PlugNmeetKeepAliveService { *; }
-keepclassmembers class com.plugnmeet.sdk.bridge.NativeBridge {
    @android.webkit.JavascriptInterface <methods>;
}

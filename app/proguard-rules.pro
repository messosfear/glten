# The JavaScript bridge is called reflectively from the WebView.
-keepclassmembers class dev.glten.MainActivity$Bridge {
    public *;
}

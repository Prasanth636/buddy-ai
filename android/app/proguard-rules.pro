-keep class com.buddyai.assistant.** { *; }
-keepclassmembers class * {
    @com.getcapacitor.PluginMethod <methods>;
}

# Keep EdgeTTS voice catalog & metadata models for Moshi reflection if consumer enables R8
-keep class com.edgetts.Voice { *; }
-keep class com.edgetts.VoiceTag { *; }
-keep class com.edgetts.internal.AudioMetadataPayload { *; }
-keep class com.edgetts.internal.MetadataItem { *; }
-keep class com.edgetts.internal.MetadataData { *; }
-keep class com.edgetts.internal.MetadataText { *; }

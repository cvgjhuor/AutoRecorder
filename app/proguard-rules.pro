# Keep ONNX Runtime and Silero VAD classes intact for release builds (Phase 2/3)
-keep class ai.onnxruntime.** { *; }
-keep class com.konovalov.vad.silero.** { *; }

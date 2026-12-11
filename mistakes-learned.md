# Mistakes Learned

Keep entries short, compact, and actionable. Review before making code changes and never repeat these mistakes.

- **Android ART `ByteBuffer.allocateDirect()`:** Allocates against ART's 256 MB non-moving Java heap, not free system RAM; never store large media/pre-buffer caches in direct/heap buffers—stream to app cache files with small I/O chunks (`32 KB`).
- **JVM Unit Tests & `android.util.Log`:** `AppLog` / logging helpers can run in JVM unit tests without `AppLogger` attached; always wrap raw `android.util.Log.*` fallbacks in `runCatching { ... }`.
- **Disk Cache Completeness Checks:** Never trust `meta.json` counts alone (`completedSegmentIndices` / `mp4CompletedBlocks`); verify the actual segment/block files exist and are non-empty on disk.
- **`MediaMuxer` Flags & PTS:** Never pass raw `MediaExtractor.sampleFlags` straight to `MediaCodec.BufferInfo.flags` (e.g., `SAMPLE_FLAG_PARTIAL_FRAME` collides with `BUFFER_FLAG_END_OF_STREAM`); map flags explicitly and normalize video/audio PTS on a shared timeline.
- **MediaMuxer + MPEG-TS Annex-B:** Feeding H.264 Annex-B samples from `MediaExtractor(.ts)` into `MediaMuxer(MUXER_OUTPUT_MPEG_4)` produces MP4s that stall ExoPlayer/`MediaCodec` (while MPV still plays them); keep single-track HLS downloads as clean `.ts` instead of remuxing.
- **Gradle Compilation Before Push:** Verify parameter names and signatures across helper calls (e.g., `verifiedAudio` parameter in `DiskPreBufferStore`) carefully before pushing to CI.
- **Module Dependency & Import Check:** When adding `AppLog`/`LogChannel` to a module for the first time (e.g., `profile`, `library`), always verify `implementation(projects.core.logging)` in that module's `build.gradle.kts` and the Kotlin `import` in the target file.
- **Kotlin Elvis + `if/else` Precedence:** Parenthesize `?: (if (...) a else null) ?: return null` so the trailing `?:` applies to the whole `if/else` expression.
- **Multi-line `Regex.containsMatchIn`:** Always pass `RegexOption.MULTILINE` when matching `^...$` patterns against multi-line strings.

package com.autorecorder.app.data.storage

/**
 * Tracks the currently open recording file path so [OrphanFileRecovery] never mistakes an active
 * stream for a power-loss orphan file.
 */
object ActiveRecordingTracker {
    @Volatile
    var activeFilePath: String? = null
}

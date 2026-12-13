package com.rtvance.lockdownlauncher

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Stage 37: each image/video gets its own repo staging file, named from its MediaStore kind and
 * `_id`. The name must be stable across retries (so a retry never creates a duplicate) and must
 * never contain a path separator (so a hostile or odd `kind` can't escape `temp_photos/`).
 */
class RepoPhotoArchiveClientTest {

    @Test
    fun imageNameUsesKindAndId() {
        assertEquals("image_42.avif", RepoPhotoArchiveClient.stagingFilename("image", 42L))
    }

    @Test
    fun videoNameUsesKindAndId() {
        assertEquals("video_7.avif", RepoPhotoArchiveClient.stagingFilename("video", 7L))
    }

    @Test
    fun pathSeparatorsAndDotsAreStripped() {
        assertEquals("etcpasswd_1.avif", RepoPhotoArchiveClient.stagingFilename("../etc/passwd", 1L))
    }

    @Test
    fun emptyKindFallsBackToMedia() {
        assertEquals("media_9.avif", RepoPhotoArchiveClient.stagingFilename("", 9L))
    }
}

package com.omacom.omawrite.sync

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Bounded clipboard push/pull helpers (pure JVM, no Android imports).
 *
 * Clipboard payloads have hard caps (512 KiB text, 12 MiB image, mirrored
 * from sync-daemon/clipboard.ts). Reading a huge image or decoding an
 * oversized base64 body into memory first and checking the size afterwards
 * can OOM the app, so the caps are enforced while reading / before decoding.
 */
object ClipboardLimits {
    sealed class ReadOutcome {
        class Data(val bytes: ByteArray) : ReadOutcome()
        object Empty : ReadOutcome()
        object Oversized : ReadOutcome()
    }

    /** Reads [input] fully, returning [ReadOutcome.Oversized] as soon as [maxBytes] is passed. */
    fun readCapped(input: InputStream, maxBytes: Int): ReadOutcome {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            total += n
            if (total > maxBytes) return ReadOutcome.Oversized
            out.write(buf, 0, n)
        }
        return if (total == 0) ReadOutcome.Empty else ReadOutcome.Data(out.toByteArray())
    }

    /**
     * Decoded byte length of a base64 string, computed from its length so an
     * oversized pull can be rejected before allocating the decoded buffer.
     */
    fun base64DecodedByteLength(b64: String): Long {
        val s = b64.trim()
        if (s.isEmpty()) return 0L
        val padding = s.takeLast(2).count { it == '=' }
        val fullGroups = (s.length / 4).toLong()
        val extra = when (s.length % 4) {
            2 -> 1L
            3 -> 2L
            else -> 0L
        }
        return (fullGroups * 3L - padding + extra).coerceAtLeast(0L)
    }
}

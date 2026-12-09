package com.d35p4c1t0.piffbackup.adoption

import com.d35p4c1t0.piffbackup.backup.RemoteRelativePath
import com.d35p4c1t0.piffbackup.rsync.StrictSshConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RemoteDirectoryBrowserTest {
    @Test
    fun `parser returns only safe immediate directory records`() {
        val output = listOf(
            "drwxr-xr-x          4,096 2026/08/24 22:14:49 Camera",
            "drwxr-xr-x          4,096 2026/08/24 22:14:49 Trips 😄/",
            "-rw-r--r--             15 2026/08/24 22:14:49 photo.jpg",
            "drwxr-xr-x          4,096 2026/08/24 22:14:49 ../escape",
            "unrelated output",
        ).joinToString("\n")

        assertEquals(
            listOf(
                RemoteDirectory("Camera", "Backups/Camera"),
                RemoteDirectory("Trips 😄", "Backups/Trips 😄"),
            ),
            RemoteDirectoryListParser.parse(RemoteRelativePath.create("Backups"), output),
        )
    }

    @Test
    fun `listing command is strict protected and nonrecursive`() {
        val arguments = RemoteDirectoryListCommand.build(
            rsyncExecutable = File("/native/rsync"),
            sshExecutable = File("/native/dbclient"),
            ssh = StrictSshConfig(
                username = "u123456",
                hostname = "u123456.your-storagebox.de",
                port = 23,
                identityFile = File("/private/key"),
                sshHomeDirectory = File("/private/home"),
            ),
            parent = RemoteRelativePath.create("Backups/Family's photos"),
        )

        assertTrue("--list-only" in arguments)
        assertTrue("--dirs" in arguments)
        assertTrue("--protect-args" in arguments)
        assertFalse(arguments.any { it.startsWith("--out-format=") })
        assertFalse("--recursive" in arguments || "-r" in arguments)
        assertFalse(arguments.any { it == "--delete" || it.startsWith("--delete-") })
        assertEquals("u123456@u123456.your-storagebox.de:Backups/Family's photos/", arguments.last())
    }

    @Test
    fun `top level parser returns only valid backup roots`() {
        val output = listOf(
            "drwxr-xr-x          4,096 2026/08/24 22:14:49 Backups/",
            "drwxr-xr-x          4,096 2026/08/24 22:14:49 Family photos/",
            "drwxr-xr-x          4,096 2026/08/24 22:14:49 backup_2026/",
        ).joinToString("\n")

        assertEquals(
            listOf(
                RemoteDirectory("backup_2026", "backup_2026"),
                RemoteDirectory("Backups", "Backups"),
            ),
            RemoteDirectoryListParser.parseTopLevel(output),
        )
    }

    @Test
    fun `top level listing addresses the account root read only`() {
        val arguments = RemoteDirectoryListCommand.buildTopLevel(
            rsyncExecutable = File("/native/rsync"),
            sshExecutable = File("/native/dbclient"),
            ssh = StrictSshConfig(
                username = "u123456",
                hostname = "u123456.your-storagebox.de",
                port = 23,
                identityFile = File("/private/key"),
                sshHomeDirectory = File("/private/home"),
            ),
        )

        assertEquals("u123456@u123456.your-storagebox.de:./", arguments.last())
        assertFalse(arguments.any { it == "--delete" || it.startsWith("--delete-") })
    }

    @Test
    fun `stream parser handles large listings split across chunks`() {
        val parent = RemoteRelativePath.create("Backups/Camera")
        val parser = RemoteDirectoryStreamParser({ line -> RemoteDirectoryListParser.parseEntryLine(parent, line) })
        val totalEntries = 5_000
        val listing = buildString {
            for (index in 1..totalEntries) {
                append("-rw-r--r--          4,096 2026/08/24 22:14:49 IMG_")
                append(index.toString().padStart(5, '0'))
                append("_long_filename_padding.jpg\n")
            }
        }
        assertTrue(listing.toByteArray().size > 256 * 1024)

        var offset = 0
        while (offset < listing.length) {
            val end = minOf(offset + 137, listing.length)
            parser.accept(listing.substring(offset, end))
            offset = end
        }

        val parsed = parser.finish()
        assertEquals(totalEntries, parsed.size)
        assertEquals("Backups/Camera/IMG_00001_long_filename_padding.jpg", parsed.first().relativePath)
        assertEquals("Backups/Camera/IMG_05000_long_filename_padding.jpg", parsed.last().relativePath)
    }

    @Test
    fun `stream parser rejects listings exceeding entry limit`() {
        val parent = RemoteRelativePath.create("Backups/Camera")
        val parser = RemoteDirectoryStreamParser(
            parseLine = { line -> RemoteDirectoryListParser.parseEntryLine(parent, line) },
            maxEntries = 2,
        )
        parser.accept(
            listOf(
                "-rw-r--r-- 1 2026/08/24 22:14:49 a.jpg",
                "-rw-r--r-- 1 2026/08/24 22:14:49 b.jpg",
                "-rw-r--r-- 1 2026/08/24 22:14:49 c.jpg",
            ).joinToString("\n"),
        )

        assertTrue(runCatching { parser.finish() }.isFailure)
    }
}

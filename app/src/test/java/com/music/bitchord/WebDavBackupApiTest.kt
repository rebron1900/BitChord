package com.music.bitchord

import com.music.bitchord.data.backup.WebDavBackupApi
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.util.Base64

class WebDavBackupApiTest {

    private fun auth(user: String, pass: String) =
        "Basic " + Base64.getEncoder().encodeToString("$user:$pass".toByteArray())

    private fun listing(vararg names: String): String = buildString {
        append("""<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">""")
        for (name in names) {
            append("<d:response><d:href>/dav/backups/bitchord-backup/history/$name</d:href></d:response>")
        }
        append("</d:multistatus>")
    }

    @Test
    fun testConnection_createsMissingFolder() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(201))
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(201))
            server.start()
            try {
                val result = WebDavBackupApi.testConnection(
                    server.url("/dav/backups").toString(), "me", "secret",
                )
                assertTrue(result.isSuccess)
                val first = server.takeRequest()
                assertEquals("PROPFIND", first.method)
                assertEquals("/dav/backups", first.path)
                assertEquals(auth("me", "secret"), first.getHeader("Authorization"))
                val second = server.takeRequest()
                assertEquals("MKCOL", second.method)
                assertEquals("/dav/backups", second.path)
                val third = server.takeRequest()
                assertEquals("PROPFIND", third.method)
                assertEquals("/dav/backups/bitchord-backup", third.path)
            } finally {
                server.shutdown()
            }
        }
    }

    @Test
    fun upload_putsLatestAndDatedSnapshot() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(207)) // base folder already exists
            server.enqueue(MockResponse().setResponseCode(207)) // backup subfolder already exists
            server.enqueue(MockResponse().setResponseCode(207)) // history subfolder already exists
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(207).setBody(listing("bitchord-backup-2026-12-16.json.gz")))
            server.start()
            try {
                val bytes = byteArrayOf(1, 2, 3, 4)
                WebDavBackupApi.upload(
                    server.url("/dav/backups").toString(), "me", "secret", bytes, LocalDate.of(2026, 12, 16),
                )
                val base = server.takeRequest()
                assertEquals("PROPFIND", base.method)
                assertEquals("/dav/backups", base.path)
                val sub = server.takeRequest()
                assertEquals("PROPFIND", sub.method)
                assertEquals("/dav/backups/bitchord-backup", sub.path)
                val hist = server.takeRequest()
                assertEquals("PROPFIND", hist.method)
                assertEquals("/dav/backups/bitchord-backup/history", hist.path)
                val put = server.takeRequest()
                assertEquals("PUT", put.method)
                assertEquals("/dav/backups/bitchord-backup/${WebDavBackupApi.FILE_NAME}", put.path)
                assertEquals("application/gzip", put.getHeader("Content-Type"))
                assertEquals(auth("me", "secret"), put.getHeader("Authorization"))
                assertArrayEquals(bytes, put.body.readByteArray())
                val snap = server.takeRequest()
                assertEquals("PUT", snap.method)
                assertEquals("/dav/backups/bitchord-backup/history/bitchord-backup-2026-12-16.json.gz", snap.path)
                assertArrayEquals(bytes, snap.body.readByteArray())
                val list = server.takeRequest()
                assertEquals("PROPFIND", list.method)
                assertEquals("/dav/backups/bitchord-backup/history/", list.path)
                assertEquals("1", list.getHeader("Depth"))
            } finally {
                server.shutdown()
            }
        }
    }

    @Test
    fun upload_prunesSnapshotsOutsideRetention() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(207))
            server.enqueue(MockResponse().setResponseCode(207))
            server.enqueue(MockResponse().setResponseCode(207))
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(
                MockResponse().setResponseCode(207).setBody(
                    listing("bitchord-backup-2026-12-16.json.gz", "bitchord-backup-2026-10-01.json.gz"),
                ),
            )
            server.enqueue(MockResponse().setResponseCode(204))
            server.start()
            try {
                WebDavBackupApi.upload(
                    server.url("/dav/backups").toString(), "me", "secret", byteArrayOf(1), LocalDate.of(2026, 12, 16),
                )
                repeat(6) { server.takeRequest() }
                val delete = server.takeRequest()
                assertEquals("DELETE", delete.method)
                assertEquals(
                    "/dav/backups/bitchord-backup/history/bitchord-backup-2026-10-01.json.gz",
                    delete.path,
                )
            } finally {
                server.shutdown()
            }
        }
    }

    @Test
    fun download_returnsFileBytes() = runBlocking {
        MockWebServer().use { server ->
            val payload = "gzipped-backup".toByteArray()
            server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(payload)))
            server.start()
            try {
                val got = WebDavBackupApi.download(server.url("/dav/backups").toString(), "me", "secret")
                assertArrayEquals(payload, got)
                val get = server.takeRequest()
                assertEquals("GET", get.method)
                assertEquals("/dav/backups/bitchord-backup/${WebDavBackupApi.FILE_NAME}", get.path)
            } finally {
                server.shutdown()
            }
        }
    }

    @Test
    fun download_404_saysNoBackupYet() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(404)) // history listing has no folder yet
            server.start()
            try {
                val error = runCatching {
                    WebDavBackupApi.download(server.url("/dav/backups").toString(), "me", "secret")
                }.exceptionOrNull()
                assertTrue(error?.message.orEmpty().contains("No WebDAV backup found"))
            } finally {
                server.shutdown()
            }
        }
    }

    @Test
    fun upload_401_explainsCredentialProblem() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(207))
            server.enqueue(MockResponse().setResponseCode(207))
            server.enqueue(MockResponse().setResponseCode(401))
            server.start()
            try {
                val error = runCatching {
                    WebDavBackupApi.upload(server.url("/dav/backups").toString(), "me", "wrong", byteArrayOf(1))
                }.exceptionOrNull()
                assertTrue(error?.message.orEmpty().contains("rejected"))
            } finally {
                server.shutdown()
            }
        }
    }

    @Test
    fun download_fallsBackToLegacyRootFile() = runBlocking {
        MockWebServer().use { server ->
            val payload = "old-location-backup".toByteArray()
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(payload)))
            server.start()
            try {
                val got = WebDavBackupApi.download(server.url("/dav/backups").toString(), "me", "secret")
                assertArrayEquals(payload, got)
                val first = server.takeRequest()
                assertEquals("/dav/backups/bitchord-backup/${WebDavBackupApi.FILE_NAME}", first.path)
                val second = server.takeRequest()
                assertEquals("/dav/backups/${WebDavBackupApi.FILE_NAME}", second.path)
            } finally {
                server.shutdown()
            }
        }
    }

    @Test
    fun download_fallsBackToNewestSnapshotWhenLatestIsMissing() = runBlocking {
        MockWebServer().use { server ->
            val payload = "snapshot-backup".toByteArray()
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(
                MockResponse().setResponseCode(207).setBody(
                    listing("bitchord-backup-2026-12-14.json.gz", "bitchord-backup-2026-12-16.json.gz"),
                ),
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(payload)))
            server.start()
            try {
                val got = WebDavBackupApi.download(server.url("/dav/backups").toString(), "me", "secret")
                assertArrayEquals(payload, got)
                repeat(3) { server.takeRequest() }
                val snap = server.takeRequest()
                assertEquals(
                    "/dav/backups/bitchord-backup/history/bitchord-backup-2026-12-16.json.gz",
                    snap.path,
                )
            } finally {
                server.shutdown()
            }
        }
    }

    @Test
    fun retentionPlan_keepsLastWeekDailyThenOnePerWeekForMonth() {
        val today = LocalDate.of(2026, 12, 16)
        val names = buildList {
            // Every day for the last 40 days.
            for (i in 0L..40L) {
                add(WebDavBackupApi.snapshotName(today.minusDays(i)))
            }
            add("notes.txt")
        }
        val plan = WebDavBackupApi.retentionPlan(names, today)
        val keptDates = plan.keep.mapNotNull { WebDavBackupApi.snapshotDate(it) }.sorted()
        // 7 daily (Dec 10..16) plus one per ISO week for the previous 4 weeks.
        assertTrue(keptDates.contains(today))
        assertTrue(keptDates.contains(today.minusDays(6)))
        assertTrue(!keptDates.contains(today.minusDays(8))) // older same-week days are pruned; the week's newest remains
        // Roughly a month of coverage, no duplicates in older weeks.
        val older = keptDates.filter { it.isBefore(today.minusDays(6)) }
        assertEquals(older.distinctBy { it.get(java.time.temporal.IsoFields.WEEK_BASED_YEAR) to it.get(java.time.temporal.IsoFields.WEEK_OF_WEEK_BASED_YEAR) }, older)
        assertTrue(older.size in 4..5)
        assertTrue(older.all { java.time.temporal.ChronoUnit.DAYS.between(it, today) in 7L..35L })
        // Non-snapshot files are never deleted.
        assertTrue("notes.txt" !in plan.remove)
        val snapshotCount = names.count { WebDavBackupApi.snapshotDate(it) != null }
        assertEquals(snapshotCount, plan.keep.size + plan.remove.size)
    }

    @Test
    fun droppingIfUrlAlreadyNamesBackupFolder() {
        assertEquals(
            "https://dav.example.com/dav/bitchord-backup",
            WebDavBackupApi.backupFolderUrl("https://dav.example.com/dav/bitchord-backup/"),
        )
        assertEquals(
            "https://dav.example.com/dav/bitchord-backup",
            WebDavBackupApi.backupFolderUrl("https://dav.example.com/dav"),
        )
        assertEquals(
            "https://dav.example.com/dav/bitchord-backup/${WebDavBackupApi.FILE_NAME}",
            WebDavBackupApi.fileUrl("https://dav.example.com/dav/"),
        )
        assertEquals(
            "https://dav.example.com/dav/bitchord-backup/history/bitchord-backup-2026-12-16.json.gz",
            WebDavBackupApi.snapshotUrl("https://dav.example.com/dav", LocalDate.of(2026, 12, 16)),
        )
    }

    @Test
    fun gzip_roundTrips() {
        val data = ByteArray(10_000) { (it % 251).toByte() }
        assertArrayEquals(data, WebDavBackupApi.gunzip(WebDavBackupApi.gzip(data)))
    }
}

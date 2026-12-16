package net.slvrprojects.hlog2.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.util.zip.ZipInputStream

class LocalSampleServerTest {

    @Test
    fun validatesExportFileNames() {
        assertTrue(LocalSampleServer.isSafeExportFileName("s_20261216T120000Z_r_1000ms_pixel.wav"))
        assertTrue(LocalSampleServer.isSafeExportFileName("s_20261216T120000Z_r_1000ms_pixel.json"))
        assertFalse(LocalSampleServer.isSafeExportFileName("../secret.wav"))
        assertFalse(LocalSampleServer.isSafeExportFileName("dir\\file.wav"))
        assertFalse(LocalSampleServer.isSafeExportFileName("notes.txt"))
        assertFalse(LocalSampleServer.isSafeExportFileName("bad\u0000.wav"))
    }

    @Test
    fun servesPageFilesAndZipOverHttp() {
        val dir = Files.createTempDirectory("hlog2-local-server").toFile()
        val server = LocalSampleServer(dir)
        try {
            val wav = File(dir, "s_20261216T120000Z_r_1000ms_test.wav")
            val json = File(dir, "s_20261216T120000Z_r_1000ms_test.json")
            wav.writeBytes(ByteArray(128) { it.toByte() })
            json.writeText("{\"app\":\"Hlog2\"}")

            server.start()
            val status = server.status.value
            assertTrue(status.error, status.running)
            assertTrue(status.port > 0)

            val page = request(status.port, "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n")
            assertTrue(page.contains("200 OK"))
            assertTrue(page.contains(wav.name))
            assertTrue(page.contains("all.zip"))

            val downloaded = request(
                status.port,
                "GET /file/${wav.name} HTTP/1.1\r\nHost: localhost\r\n\r\n",
            )
            assertTrue(downloaded.contains("200 OK"))
            val body = downloaded.substringAfter("\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
            assertEquals(wav.readBytes().toList(), body.toList())

            val zipResponse = request(
                status.port,
                "GET /all.zip HTTP/1.1\r\nHost: localhost\r\n\r\n",
            )
            assertTrue(zipResponse.contains("200 OK"))
            val zipBytes = zipResponse.substringAfter("\r\n\r\n")
                .toByteArray(Charsets.ISO_8859_1)
            val entries = mutableListOf<String>()
            ZipInputStream(zipBytes.inputStream()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    entries += entry.name
                    entry = zip.nextEntry
                }
            }
            assertTrue(entries.contains(wav.name))
            assertTrue(entries.contains(json.name))

            val missing = request(
                status.port,
                "GET /file/..%2Fsecret.wav HTTP/1.1\r\nHost: localhost\r\n\r\n",
            )
            assertTrue(missing.contains("404 Not Found"))
        } finally {
            server.stop()
            dir.deleteRecursively()
        }
    }

    private fun request(port: Int, text: String): String {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().apply {
                write(text.toByteArray(Charsets.ISO_8859_1))
                flush()
            }
            val input = BufferedInputStream(socket.getInputStream())
            val response = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                response.write(buffer, 0, read)
            }
            return response.toString(Charsets.ISO_8859_1.name())
        }
    }
}

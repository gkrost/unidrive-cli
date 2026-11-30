package org.krost.unidrive.hydration

import org.krost.unidrive.io.stagingSiblingName
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#508: the stall watchdog, the pacer and the progress meter read a download's bytes from its staging
 * files. The providers' own staging name carries a random part (writeStagedDownload, windows#454), so it is found by the
 * mount's name as a prefix, and the mount's name is short enough that the provider never falls back to a name without it.
 */
class HydrationStagingTest {
    private val dir: Path = createTempDirectory("hydration-staging")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun the_bytes_of_a_provider_staging_file_with_a_random_part_are_measured() {
        val staged = dir.resolve(HydrationStaging.stagingName("report.pdf"))
        // As writeStagedDownload names it: the mount's name, `.<uuid>`, `.unidrive-tmp`.
        dir.resolve(stagingSiblingName(staged.fileName.toString(), ".${UUID.randomUUID()}.unidrive-tmp")).writeBytes(ByteArray(5))
        assertEquals(5L, StagedDownload(staged).bytes())
    }

    @Test
    fun the_bytes_of_a_provider_staging_file_without_a_random_part_are_measured() {
        val staged = dir.resolve(HydrationStaging.stagingName("report.pdf"))
        // As the Internxt download names it.
        dir.resolve(staged.fileName.toString() + ".unidrive-tmp").writeBytes(ByteArray(7))
        assertEquals(7L, StagedDownload(staged).bytes())
    }

    @Test
    fun the_resume_record_beside_an_empty_partial_is_not_taken_for_the_download() {
        val staged = dir.resolve(HydrationStaging.stagingName("report.pdf"))
        val name = staged.fileName.toString()
        dir.resolve("$name.part.unidrive-tmp").writeBytes(ByteArray(0))
        dir.resolve("$name.resume.unidrive-tmp").writeBytes(ByteArray(150))
        val download = StagedDownload(staged)
        assertEquals(0L, download.bytes())

        dir.resolve("$name.part.unidrive-tmp").writeBytes(ByteArray(4096))
        assertEquals(4096L, download.bytes(), "the first look did not latch onto the record")
    }

    @Test
    fun another_downloads_staging_file_in_the_same_folder_is_not_counted() {
        val staged = dir.resolve(HydrationStaging.stagingName("report.pdf"))
        val other = dir.resolve(HydrationStaging.stagingName("report.pdf"))
        dir.resolve(other.fileName.toString() + ".${UUID.randomUUID()}.unidrive-tmp").writeBytes(ByteArray(9))
        assertEquals(0L, StagedDownload(staged).bytes())
    }

    @Test
    fun a_long_cache_name_leaves_the_provider_room_for_its_staging_suffix() {
        // 200 bytes: `name.hydrating-<uuid>` fits in 255, but the provider's `.<uuid>.unidrive-tmp` on top would not.
        val longName = "a".repeat(196) + ".bin"
        val staged = dir.resolve(HydrationStaging.stagingName(longName))
        val providers = stagingSiblingName(staged.fileName.toString(), ".${UUID.randomUUID()}.unidrive-tmp")
        assertTrue(providers.startsWith(staged.fileName.toString()), "the provider keeps the mount's name: $providers")
        dir.resolve(providers).writeBytes(ByteArray(3))
        assertEquals(3L, StagedDownload(staged).bytes())
    }

    @Test
    fun readers_polling_one_download_list_the_folder_once_however_many_siblings_it_holds() {
        val staged = dir.resolve(HydrationStaging.stagingName("report.pdf"))
        repeat(2000) { dir.resolve("cached-$it.bin").writeBytes(ByteArray(1)) }
        val providers = dir.resolve(staged.fileName.toString() + ".${UUID.randomUUID()}.unidrive-tmp")
        providers.writeBytes(ByteArray(5))
        val download = StagedDownload(staged)
        // Two readers' progress tickers and the watchdog sample the same download, while the provider writes on.
        repeat(50) { i ->
            Files.write(providers, ByteArray(1), java.nio.file.StandardOpenOption.APPEND)
            assertEquals(6L + i, download.bytes(), "reader 1")
            assertEquals(6L + i, download.bytes(), "reader 2")
        }
        assertEquals(1, download.folderListings, "the provider's staging file is found once, then only its size is read")
    }

    @Test
    fun an_abandoned_attempts_bytes_are_carried_and_the_next_attempts_file_is_found_anew() {
        val staged = dir.resolve(HydrationStaging.stagingName("report.pdf"))
        val first = dir.resolve(staged.fileName.toString() + ".${UUID.randomUUID()}.unidrive-tmp")
        first.writeBytes(ByteArray(90))
        val download = StagedDownload(staged)
        assertEquals(90L, download.bytes())
        Files.delete(first)
        download.attemptAbandoned()
        val second = dir.resolve(staged.fileName.toString() + ".${UUID.randomUUID()}.unidrive-tmp")
        second.writeBytes(ByteArray(40))
        assertEquals(40L, download.bytes(), "the current attempt starts from its own bytes")
        Files.move(second, staged)
        staged.writeBytes(ByteArray(100))
        assertEquals(100L, download.bytes())
        assertEquals(190L, download.bytesMoved(), "every attempt's bytes are moved bytes")
    }

    @Test
    fun a_short_cache_name_keeps_its_name_in_the_staging_name() {
        val name = HydrationStaging.stagingName("report.pdf")
        assertTrue(name.startsWith("report.pdf.hydrating-"), name)
        assertTrue(Files.notExists(dir.resolve(name)))
    }

    // The JDK throws (and swallows) NoSuchFileException / FileAlreadyExistsException inside file calls; JFR sees every throw.
    private fun filesystemThrows(block: () -> Unit): List<String> {
        jdk.jfr.Recording().use { rec ->
            rec.enable("jdk.JavaExceptionThrow").withStackTrace()
            rec.start()
            block()
            rec.stop()
            val out = java.nio.file.Files.createTempFile("jfr-1087", ".jfr")
            try {
                rec.dump(out)
                return jdk.jfr.consumer.RecordingFile.readAllEvents(out)
                    .filter { it.eventType.name == "jdk.JavaExceptionThrow" }
                    .mapNotNull { it.getClass("thrownClass")?.name }
                    .filter { it.endsWith("NoSuchFileException") || it.endsWith("FileAlreadyExistsException") }
            } finally {
                java.nio.file.Files.deleteIfExists(out)
            }
        }
    }

    @Test
    fun polling_a_missing_staging_file_throws_no_file_exception_and_measures_zero() {
        val download = StagedDownload(dir.resolve(HydrationStaging.stagingName("gone.bin")))
        var bytes = -1L
        val thrown = filesystemThrows { repeat(20) { bytes = download.bytes() } }
        assertEquals(0L, bytes)
        assertEquals(emptyList<String>(), thrown)
    }

    @Test
    fun an_empty_mount_staging_file_is_still_measured_as_zero_and_a_present_one_by_its_size() {
        val staged = dir.resolve(HydrationStaging.stagingName("here.bin"))
        staged.writeBytes(ByteArray(0))
        assertEquals(0L, StagedDownload(staged).bytes())
        staged.writeBytes(ByteArray(11))
        assertEquals(11L, StagedDownload(staged).bytes())
    }
}

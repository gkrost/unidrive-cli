package org.krost.unidrive.s3

import org.krost.unidrive.ConfigurationException
import org.krost.unidrive.testing.TestScratch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * #1475: S3 keys come from `config.toml` (protected per field) or `profile add --secret-stdin`, never from the
 * environment. No start reads `AWS_*` or `S3_BUCKET`, so the factory maps none and a profile that holds the keys
 * only in the environment is refused at start naming the first missing key.
 */
class S3NoEnvironmentPathTest {
    @Test
    fun `the factory maps no environment variable to a key`() {
        assertEquals(emptyMap(), S3ProviderFactory().envVarMappings())
    }

    @Test
    fun `a profile whose keys are only in the environment is refused at start naming access_key_id`() {
        val dir = TestScratch.directory("s3-no-env")

        val refusal =
            assertFailsWith<ConfigurationException> {
                S3ProviderFactory().create(mapOf("bucket" to "mybucket"), dir)
            }

        assertTrue("access_key_id" in refusal.message.orEmpty(), refusal.message)
    }

    @Test
    fun `the start refusal of a missing key says where it goes and that the environment is not read`() {
        val dir = TestScratch.directory("s3-no-env-hint")

        for ((props, key) in listOf(
            emptyMap<String, String?>() to "bucket",
            mapOf("bucket" to "mybucket") to "access_key_id",
            mapOf("bucket" to "mybucket", "access_key_id" to "AKID") to "secret_access_key",
        )) {
            val message = assertFailsWith<ConfigurationException> { S3ProviderFactory().create(props, dir) }.message.orEmpty()
            assertTrue("'$key'" in message && "config.toml" in message && "environment" in message && "not read" in message, message)
        }
    }
}
